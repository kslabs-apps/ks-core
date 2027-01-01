#!/usr/bin/env node
// The release verification: run by the shared release workflows on the exact files of the draft
// release, before the owner approves publishing, and once more after it
// (specs/release-workflow.md, "Draft, verify, publish"). Node's standard library, plus git, gh
// and the platform's own tools (aapt2, apksigner, keytool, adb; hdiutil, plutil; PowerShell).
//
//   node release-verify.mjs <command> --dir <release files> --repo <owner/name> --tag <tag>
//       --version <X.Y.Z> [--report] [--only <kinds>] [--previous <dir>] [--cert <sha256>]
//       [--apps <the desktop-apps JSON, when one release holds several desktop apps>]
//       identity: [--renamed-from <comma-separated prior product names>]
//       start: [--clean-exit]
//       selftest: --app <id> --required <selftest-required.json> [--timeout s] [--shots dir] [--alias-env NAME]
//
//   files      SHA256SUMS matches the files, and the draft holds exactly them.
//   updater    The release is a normal one to this updater and to the previous release's.
//   previous   Downloads the previous release's files of the same kinds into --previous.
//   baseline   After publishing: attaches download-baseline.json (the release's download counts
//              then, and the earlier releases' files this run's `previous` downloaded).
//   identity   Version, name, application or bundle ID and signing inside each file; and that every
//              program inside a Mac app can load the app's own libraries once signed.
//   start      Installs and starts each file this runner can run (Android: a booted emulator), and
//              uninstalls it. --clean-exit: a desktop app must also end by itself when asked to.
//   selftest   Installs each DEV desktop file, runs the installed app's built-in self-test
//              (run-selftest.mjs, specs/release-workflow.md, "Self-test gate") and uninstalls it.
//   unchanged  The draft still holds exactly the verified files (just before publishing).
//   published  The releases API shows the release as published, and as the latest if it is one.
//              The one command that needs no --dir.
//
// `published` and `baseline` run when a release is public already, too late to stop it: `--rehearse`
// runs them before, on what publishing would make of the draft, and changes nothing on GitHub.
// `--dir` holds files/ and meta/ (SHA256SUMS; release.json and releases.json for a release).
// `--report` (a DEV build) prints every problem as a warning and never fails.

import { execFileSync, spawn, spawnSync } from "node:child_process";
import { createHash } from "node:crypto";
import { appendFileSync, closeSync, cpSync, existsSync, mkdirSync, mkdtempSync, openSync, readdirSync, readFileSync, readSync, realpathSync, rmSync, statSync, writeFileSync } from "node:fs";
import { homedir, tmpdir } from "node:os";
import { basename, dirname, join, resolve } from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";
import { appRelease, infixOf, parseApps, parseRenamedFrom } from "./desktop-apps.mjs";
import { aabAttribute, aapt2, checkFile, installerWant, msiProperty, powershell, zipEntries } from "./release-version.mjs";

const TV = /google-?tv|android-?tv|[-_.]tv[-_.]/i;
const KS_UTILITY = `https://github.com/${process.env.KS_UTILITY_REPO || "kslabs-apps/ks-core"}.git`;

/**
 * What a release file is: its kind and the updater's platform for it; null for other files. In a
 * `google-tv-v…` release every APK is the TV's, also one whose name does not say so (a TV-only app).
 */
export function classify(name, tag = "") {
  const n = name.toLowerCase();
  const tv = TV.test(n) || tag.startsWith("google-tv-");
  if (n.endsWith(".apk")) return { kind: "apk", platform: tv ? "google-tv" : "android" };
  if (n.endsWith(".aab")) return { kind: "aab", platform: tv ? "google-tv" : "android" };
  if (n.endsWith(".dmg")) {
    const platform = /x64|x86_64|amd64|intel/.test(n) ? "macos-x64" : "macos-arm64";
    return { kind: "dmg", platform };
  }
  if (n.endsWith(".msi")) return { kind: "msi", platform: "windows-x64" };
  if (n.endsWith(".exe")) return { kind: "exe", platform: "windows-x64" };
  if (n.endsWith(".zip") && n.includes("extension")) return { kind: "extension", platform: "chrome" };
  return null;
}

/** Two files are the same product's when kind and platform agree. */
const sameTarget = (a, b) => a && b && a.kind === b.kind && a.platform === b.platform;

export const sha256 = (file) => createHash("sha256").update(readFileSync(file)).digest("hex");

/** `<hex>  <name>` lines as name → hex. */
export function parseSums(text) {
  const sums = new Map();
  for (const line of text.split("\n")) {
    const m = /^([0-9a-f]{64}) [ *](.+?)\r?$/.exec(line);
    if (m) sums.set(m[2], m[1]);
  }
  return sums;
}

/** The files in `dir/files` against `dir/meta/SHA256SUMS` (the SHA256SUMS file itself aside). */
export function sumProblems(dir) {
  const sums = parseSums(readFileSync(join(dir, "meta", "SHA256SUMS"), "utf8"));
  const files = readdirSync(join(dir, "files")).filter((f) => f !== "SHA256SUMS");
  const problems = [];
  if (sums.size === 0) problems.push("SHA256SUMS lists no file");
  for (const f of files) {
    if (!sums.has(f)) problems.push(`${f} is not in SHA256SUMS`);
    else if (sha256(join(dir, "files", f)) !== sums.get(f)) problems.push(`${f} does not match SHA256SUMS`);
  }
  for (const f of sums.keys()) if (!files.includes(f)) problems.push(`SHA256SUMS lists ${f}, which is not in the release`);
  return problems;
}

const SIGNATURE = "SHA256SUMS.sig";

/**
 * A release's assets (GitHub's JSON) against the verified SHA256SUMS: nothing added, removed or
 * changed. The one file publishing may add is SHA256SUMS.sig, the update signature; where this
 * job made it (`signatureText`), the release must hold exactly that. A draft from our own computers
 * also has files-sha256, the digest of SHA256SUMS (release-files.mjs).
 */
export function assetProblems(release, sumsText, signatureText = null) {
  const want = parseSums(sumsText);
  want.set("SHA256SUMS", createHash("sha256").update(sumsText).digest("hex"));
  if (signatureText !== null) want.set(SIGNATURE, createHash("sha256").update(signatureText).digest("hex"));
  const problems = [];
  const seen = new Set();
  for (const a of release.assets ?? []) {
    seen.add(a.name);
    if (a.name === SIGNATURE && signatureText === null) continue;
    if (a.name === "files-sha256" && !want.has(a.name)) want.set(a.name, createHash("sha256").update(`${want.get("SHA256SUMS")}\n`).digest("hex"));
    if (!want.has(a.name)) problems.push(`the release has an unverified file: ${a.name}`);
    else if (a.digest !== `sha256:${want.get(a.name)}`) problems.push(`${a.name} in the release is not the verified file (${a.digest ?? "no digest"})`);
  }
  for (const name of want.keys()) if (!seen.has(name)) problems.push(`the release lacks ${name}`);
  return problems;
}

/**
 * The newest published release (no draft, no pre-release) below `version` that has a file of the
 * same kind and platform as `target`, with that file's name; null for a first release.
 * `tagVersion` and `isNewer` are the updater's. With several desktop apps, `mine` narrows each
 * release to the target app's files.
 */
export function previousRelease(releases, version, target, { tagVersion, isNewerVersion }, mine = (r) => r) {
  let best = null;
  for (const r of releases) {
    if (r.draft || r.prerelease) continue;
    const v = tagVersion(r.tag_name, target.platform);
    if (v === null || !isNewerVersion(version, v)) continue;
    const asset = (mine(r).assets ?? []).find((a) => sameTarget(classify(a.name, r.tag_name), target));
    if (asset && (best === null || isNewerVersion(v, best.version))) best = { version: v, release: r, asset: asset.name };
  }
  return best;
}

/** Why `updater` (ks-utility's appUpdate module) would not take `release` from `from` for `target`. */
export function updaterProblems(updater, release, releases, repo, target, file, version, from, who) {
  const problems = [];
  const published = { ...release, draft: false };
  if (published.prerelease) problems.push("the release is marked as a pre-release");
  const list = [published, ...releases.filter((r) => r.tag_name !== published.tag_name)];
  const found = updater.parseReleases
    ? updater.parseReleases(list, repo, target.platform)
    : updater.parseRelease(published, repo);
  if (!found || found.version !== version) {
    problems.push(`${who}: for ${target.platform} it finds ${found ? found.version : "no release"}, not ${version}`);
    return problems;
  }
  if (target.platform === "chrome") {
    if (from && !updater.isNewerVersion(found.version, from)) problems.push(`${who}: ${version} is not newer than ${from}`);
    return problems;
  }
  // A phone never takes the TV build: the Kotlin updater (the one in the apps with APKs) never
  // does, while the TypeScript one of a previous ks-utility (before v0.20.0) could.
  const assets = target.platform === "android" ? found.assets.filter((a) => !TV.test(a.name)) : found.assets;
  const asset = updater.pickAsset(assets, target.platform, repo);
  if (from) {
    const outcome = updater.decide(found, from, asset);
    if (outcome.result !== "available") problems.push(`${who}: from ${from} the ${target.platform} outcome is ${outcome.result}, not an update`);
  }
  if (asset?.name !== file) problems.push(`${who}: for ${target.platform} it picks ${asset?.name ?? "no file"}, not ${file}`);
  return problems;
}

/**
 * The former app's installed copies from before its updater took only its own file take the
 * largest installer of a release: it must be theirs, unless the app names the release from which
 * its copies know better (`own-files-since`) and that release is out.
 */
export function formerCopyProblems(updater, release, releases, repo, target, file, app) {
  const found = updater.parseRelease({ ...release, draft: false }, repo);
  const picked = found ? updater.pickAsset(found.assets, target.platform, repo)?.name : undefined;
  if (picked === file) return [];
  const since = app["own-files-since"];
  if (since && releases.some((r) => r.tag_name === since && !r.draft && !r.prerelease)) {
    console.log(`::notice::copies older than ${since} would take ${picked ?? "no file"} for ${target.platform}, not ${file}`);
    return [];
  }
  return [`installed copies that take the larger file would pick ${picked ?? "no file"} for ${target.platform}, not ${file}: keep ${app.name}'s file the larger, or first release the updater that takes only its own file and name that release in own-files-since${since ? ` (${since} is not a published release)` : ""}`];
}

/** The built version is a release to the updater: it checks by itself and is up to date with itself. */
export function builtVersionProblems(updater, version) {
  const problems = [];
  if (updater.isDevBuild?.(version)) problems.push(`the updater takes ${version} for a DEV build`);
  if (!updater.isCheckDue(true, version, null, Date.now())) problems.push(`an app of version ${version} would never check for updates`);
  if (updater.isNewerVersion(version, version)) problems.push(`${version} counts as newer than itself`);
  return problems;
}

/**
 * Why a desktop file is not the app `app` says it is (several apps in one release): its bundle ID,
 * and its name (the .app folder on a Mac, the product name on Windows). A DEV build has the DEV ones.
 */
export function appIdentityProblems(file, kind, now, app, dev = false) {
  const problems = [];
  const name = dev ? `${app.name} DEV` : app.name;
  const got = kind === "dmg" ? now.bundle : now.name;
  if (got !== name) problems.push(`${file}: the app is called "${got ?? "(none)"}", not "${name}"`);
  if (kind === "dmg") {
    const id = dev ? `${app["bundle-id"]}.dev` : app["bundle-id"];
    if (now.id !== id) problems.push(`${file}: the bundle ID is ${now.id || "(none)"}, not ${id}`);
  }
  return problems;
}

/**
 * Why an identity read from a production file is wrong, also against the previous release's file.
 * `renamedFrom`: prior product name(s) the app may have had (single string, comma-separated, or array).
 */
export function identityProblems(file, now, before = null, renamedFrom = null) {
  const priorNames = parseRenamedFrom(renamedFrom);
  const problems = [];
  if (now.id !== undefined) {
    if (!now.id || !now.id.startsWith("com.ks.")) problems.push(`${file}: the ID ${now.id || "(none)"} does not start with com.ks.`);
    else if (/\.(dev|debug)$/.test(now.id)) problems.push(`${file}: a DEV or debug ID, ${now.id}`);
  }
  if (!now.name) problems.push(`${file}: no product name`);
  else if (/\b(DEV|debug)\b/i.test(now.name)) problems.push(`${file}: a DEV name, "${now.name}"`);
  if (now.cert !== undefined && !now.cert) problems.push(`${file}: not signed, or the certificate cannot be read`);
  if (before) {
    for (const [k, what] of [["id", "ID"], ["name", "name"], ["cert", "signing certificate"], ["upgradeCode", "MSI UpgradeCode"]]) {
      if (k === "name" && priorNames.includes(before.name)) continue;
      if (before[k] && now[k] !== before[k]) problems.push(`${file}: the ${what} is ${now[k] || "(none)"}; the previous release has ${before[k]} (production identities never change)`);
    }
    if (before.code && !(Number(now.code) > Number(before.code))) problems.push(`${file}: versionCode ${now.code} is not above the previous release's ${before.code}`);
  }
  return problems;
}

const run = (command, args, options = {}) => execFileSync(command, args, { encoding: "utf8", stdio: ["ignore", "pipe", "pipe"], maxBuffer: 64 << 20, ...options }).trim();
const sleep = (ms) => new Promise((done) => setTimeout(done, ms));
const colonless = (hex) => (hex ?? "").replaceAll(":", "").toLowerCase();

function withDmg(file, use) {
  const mount = mkdtempSync(join(tmpdir(), "ks-dmg-"));
  run("hdiutil", ["attach", "-nobrowse", "-readonly", "-mountpoint", mount, file]);
  try {
    const bundle = readdirSync(mount).find((f) => f.endsWith(".app"));
    if (!bundle) throw new Error(`${basename(file)} holds no .app`);
    return use(join(mount, bundle), bundle);
  } finally {
    try { run("hdiutil", ["detach", mount, "-force"]); } catch { /* the runner is thrown away */ }
  }
}

const plist = (app, key) => run("plutil", ["-extract", key, "raw", join(app, "Contents", "Info.plist")]);

/** A library path that starts at the program or its bundle: the app's own library, not the system's. */
const OWN_LIBRARY = /^@(rpath|loader_path|executable_path)\//;

/**
 * Why macOS would not start one program inside an app, or not outside our own computers. `links`: the
 * libraries it names (otool -L); `signature`: codesign's description; `entitlements`: its XML.
 * With the hardened runtime macOS loads only libraries of the same Team ID. Our own certificate has
 * none, so a program with its own libraries needs the entitlement, or it ends at once: Griha Hub
 * 1.14.1 was public with an ffmpeg and ffprobe that never started.
 */
export function programProblems({ name, links, signature, entitlements, executable }) {
  const problems = [];
  if (!executable) problems.push(`${name} is a program without the execute bit`);
  const own = links.filter((l) => OWN_LIBRARY.test(l));
  const hardened = /^CodeDirectory .*flags=0x[0-9a-f]+\([^)]*\bruntime\b/m.test(signature);
  const team = /^TeamIdentifier=(?!not set)\S/m.test(signature);
  const allowed = /<key>com\.apple\.security\.cs\.disable-library-validation<\/key>\s*<true\s*\/>/.test(entitlements);
  if (own.length > 0 && hardened && !team && !allowed) problems.push(`${name} loads the app's own ${own[0]}, but is signed without a Team ID and without com.apple.security.cs.disable-library-validation: macOS refuses the library and the program does not start`);
  return problems;
}

/** Whether a file is a Mach-O program or library of one chip (Apple silicon only, so never a universal one). */
function machO(file) {
  const head = Buffer.alloc(16);
  const fd = openSync(file, "r");
  try { if (readSync(fd, head, 0, 16, 0) < 16 || head.readUInt32LE(0) !== 0xfeedfacf) return null; } finally { closeSync(fd); }
  return head.readUInt32LE(12) === 2 ? "program" : "library";
}

/** programProblems for every program inside a .app, and any library of the building computer the app would look for. */
export function macProgramProblems(app) {
  const problems = [];
  for (const entry of readdirSync(join(app, "Contents"), { recursive: true, withFileTypes: true })) {
    if (!entry.isFile()) continue;
    const file = join(entry.parentPath, entry.name);
    const what = machO(file);
    if (!what) continue;
    const name = file.slice(app.length + 1);
    const links = run("otool", ["-L", file]).split("\n").slice(1).map((l) => l.trim().replace(/ \(.*$/, ""));
    for (const l of links) if (/^(\/opt\/homebrew|\/usr\/local|\/Users)\//.test(l)) problems.push(`${name} looks for ${l}, a library of the computer that built it`);
    if (what !== "program") continue;
    const signed = spawnSync("codesign", ["-dv", "--entitlements", "-", "--xml", file], { encoding: "utf8" });
    problems.push(...programProblems({ name, links, signature: signed.stderr ?? "", entitlements: signed.stdout ?? "", executable: (statSync(file).mode & 0o100) !== 0 }));
  }
  return problems;
}

/** What a file says it is: id, name, cert, code, upgradeCode, version (those its kind has). */
export function readIdentity(file, kind) {
  if (kind === "apk") {
    const badging = run(aapt2(), ["dump", "badging", file]);
    const sdk = process.env.ANDROID_HOME ?? process.env.ANDROID_SDK_ROOT;
    const tools = join(sdk, "build-tools");
    const newest = readdirSync(tools).sort((a, b) => a.localeCompare(b, "en", { numeric: true })).at(-1);
    const signer = run(join(tools, newest, "apksigner"), ["verify", "--print-certs", file]);
    return {
      id: /^package: name='([^']*)'/m.exec(badging)?.[1],
      code: /versionCode='(\d+)'/.exec(badging)?.[1],
      name: /^application-label:'([^']*)'/m.exec(badging)?.[1],
      cert: colonless(/certificate SHA-256 digest: ([0-9a-f]+)/i.exec(signer)?.[1]),
    };
  }
  if (kind === "aab") {
    const aab = readFileSync(file);
    const verified = run("jarsigner", ["-verify", file]);
    const printed = run("keytool", ["-J-Duser.language=en", "-printcert", "-jarfile", file]);
    return {
      id: aabAttribute(aab, "package"),
      // The label is a resource reference in a bundle; the APK of the same build carries the name.
      name: "(the APK's)",
      cert: /jar verified/.test(verified) ? colonless(/SHA256:\s*([0-9A-Fa-f:]+)/.exec(printed)?.[1]) : "",
    };
  }
  if (kind === "dmg") return withDmg(file, (app, bundle) => ({ id: plist(app, "CFBundleIdentifier"), name: plist(app, "CFBundleName"), bundle: bundle.replace(/\.app$/, ""), version: plist(app, "CFBundleShortVersionString") }));
  if (kind === "msi") return { name: msiProperty(file, "ProductName"), upgradeCode: msiProperty(file, "UpgradeCode"), version: msiProperty(file, "ProductVersion") };
  if (kind === "exe") {
    const out = powershell("$v = (Get-Item -LiteralPath $env:KS_FILE).VersionInfo; \"$($v.ProductName)`n$($v.ProductVersion)\"", { KS_FILE: resolve(file) }).split(/\r?\n/);
    return { name: out[0]?.trim(), version: out[1]?.trim() };
  }
  if (kind === "extension") {
    const entries = zipEntries(readFileSync(file));
    const json = (n) => { const e = entries.find((x) => x.name === n); return e ? JSON.parse(e.data().toString("utf8")) : null; };
    const manifest = json("manifest.json");
    if (!manifest) throw new Error(`${basename(file)} has no manifest.json`);
    let name = manifest.name;
    const key = /^__MSG_(\w+)__$/.exec(name ?? "")?.[1];
    if (key) name = json(`_locales/${manifest.default_locale}/messages.json`)?.[key]?.message;
    return { name, version: manifest.version };
  }
  throw new Error(`${basename(file)}: a file type that cannot be read`);
}

/**
 * The version and identity problems of one release file. `cert`: the production key's, for
 * Android. `app`: the desktop app the file is for, when the release holds several.
 */
function fileProblems(file, kind, version, previousFile, cert, app = null, dev = false, renamedFrom = null) {
  const name = basename(file);
  const problems = [];
  if (name.includes("-dev")) problems.push(`${name}: a DEV file name`);
  // The same version check as in the build, on the draft's file. A dmg is read inside as well; an
  // msi's app image exists only in the build, so here its ProductVersion and the installed app count.
  if (kind === "apk" || kind === "aab" || kind === "dmg") {
    problems.push(...checkFile(file, version).problems);
  }
  if (kind === "dmg") problems.push(...withDmg(file, (app) => macProgramProblems(app)).map((p) => `${name}: ${p}`));
  const now = readIdentity(file, kind);
  const before = previousFile ? readIdentity(previousFile, kind) : null;
  console.log(`${name}: ${JSON.stringify(now)}`);
  console.log(before ? `previous ${basename(previousFile)}: ${JSON.stringify(before)}` : `${name}: no previous release to compare with`);
  problems.push(...identityProblems(name, now, before, app ? app["renamed-from"] : renamedFrom));
  if (app) problems.push(...appIdentityProblems(name, kind, now, app, dev));
  if (cert && (kind === "apk" || kind === "aab") && now.cert !== colonless(cert)) problems.push(`${name}: signed with ${now.cert || "nothing"}, not the release key ${colonless(cert)}`);
  if (now.version !== undefined) {
    // Windows writes an .exe's version with a fourth number.
    const got = kind === "exe" ? now.version.replace(/^(\d+\.\d+\.\d+)\.0$/, "$1") : now.version;
    const want = kind === "dmg" || kind === "msi" ? installerWant(version, got) : version;
    if (got !== want) problems.push(`${name} reports version ${now.version}, not ${want}`);
  }
  return problems;
}

// ----- install and start -----

const ALIVE_MS = 20_000;

/** Parses terminated PIDs from `taskkill /T /F` output (ignoring "(child of PID ...)"). */
export function parseTaskkillPids(output) {
  const pids = new Set();
  for (const m of (output ?? "").matchAll(/\bwith PID\s+(\d+)\b/g)) pids.add(Number(m[1]));
  return [...pids];
}

function isPidAlive(pid) {
  try {
    process.kill(pid, 0);
    return true;
  } catch (e) {
    return e?.code === "EPERM";
  }
}

async function waitWithTimeout(promise, ms) {
  let timer;
  try {
    await Promise.race([
      promise,
      new Promise((done) => { timer = setTimeout(done, ms); }),
    ]);
  } finally {
    clearTimeout(timer);
  }
}

// The process $env:KS_PID and everything below it, as $seen.
const TREE = "$seen = @([int]$env:KS_PID); $q = [System.Collections.Generic.Queue[int]]::new(); $q.Enqueue([int]$env:KS_PID); $all = Get-CimInstance Win32_Process | Select-Object ProcessId, ParentProcessId; while ($q.Count) { $cur = $q.Dequeue(); foreach ($c in ($all | Where-Object { $_.ParentProcessId -eq $cur })) { if ($seen -notcontains $c.ProcessId) { $seen += [int]$c.ProcessId; $q.Enqueue([int]$c.ProcessId) } } }; ";

/** Is the app in this checkout a tray app: `"tray": true` in its ks-suite.json? */
export function isTrayApp(dir = process.cwd()) {
  const card = join(dir, "ks-suite.json");
  return existsSync(card) && JSON.parse(readFileSync(card, "utf8")).tray === true;
}

// On a runner only: on a person's Mac the same bundle id may be the app they are using.
function quitByBundleId(id) {
  if (process.env.GITHUB_ACTIONS !== "true") return;
  spawnSync("osascript", ["-e", "on run argv", "-e", "tell application id (item 1 of argv) to quit", "-e", "end run", id], { stdio: "ignore", timeout: 5_000 });
}

/**
 * Asks `child` to end as the system does (Windows: its windows are closed; elsewhere SIGTERM) and
 * says what was wrong: it stays, or ends with an error. `exit()` is its exit code or signal so far.
 * A `tray` app (ks-suite.json) stays in the notification area when its windows close, so on Windows
 * it must stay up for `residentMs` more and is then stopped. On macOS it is first asked by its
 * `bundleId`, as the Dock does, and by SIGTERM when that does not end it.
 */
export async function quitProblems(what, child, exited, exit, { platform = process.platform, ps = powershell, timeoutMs = 20_000, tray = false, residentMs = 5_000, bundleId = "", askToQuit = quitByBundleId } = {}) {
  if (tray && platform === "win32") {
    await waitWithTimeout(exited, residentMs);
    if (exit() !== null) return [`${what} is a tray app but ended by itself (${exit()})`];
    ps("Stop-Process -Id ([int]$env:KS_PID) -Force", { KS_PID: String(child.pid) });
    await waitWithTimeout(exited, timeoutMs);
    if (exit() === null) return [`${what} is still there ${timeoutMs / 1000} s after it was stopped`];
    console.log(`${what}: a tray app, stayed up and was stopped`);
    return [];
  }
  if (tray && platform === "darwin" && bundleId) {
    askToQuit(bundleId);
    await waitWithTimeout(exited, residentMs);
    if (exit() === 0) { console.log(`${what}: ended when asked to`); return []; }
    if (exit() !== null) return [`${what} ended with an error when asked to quit (${exit()})`];
  }
  if (platform === "win32") {
    ps(`${TREE}foreach ($id in $seen) { $p = Get-Process -Id $id -ErrorAction SilentlyContinue; if ($p -and $p.MainWindowHandle -ne 0) { [void]$p.CloseMainWindow() } }`, { KS_PID: String(child.pid) });
  } else child.kill("SIGTERM");
  await waitWithTimeout(exited, timeoutMs);
  const ended = exit();
  if (ended === null) return [`${what} does not end when asked to (${timeoutMs / 1000} s)`];
  const clean = platform === "win32" ? [0] : [0, "SIGTERM", 143]; // 143: a JVM ended by SIGTERM
  if (!clean.includes(ended)) return [`${what} ended with an error when asked to quit (${ended})`];
  console.log(`${what}: ended when asked to`);
  return [];
}

/** Stops `child` (and on Windows its process tree) and waits until every process exits. */
export async function stopProcessTree(child, exited, {
  platform = process.platform,
  runFn = run,
  ps = powershell,
  isAlive = isPidAlive,
  timeoutMs = 15_000,
  pollMs = 100,
} = {}) {
  const pids = new Set(child.pid ? [child.pid] : []);
  if (platform === "win32" && child.pid) {
    try {
      const tree = ps(
        `${TREE}$seen -join ','`,
        { KS_PID: String(child.pid) },
      );
      for (const s of tree.split(",")) {
        const n = Number(s.trim());
        if (Number.isInteger(n) && n > 0) pids.add(n);
      }
    } catch { /* best-effort snapshot before taskkill */ }
    try {
      const out = runFn("taskkill", ["/PID", String(child.pid), "/T", "/F"]);
      for (const p of parseTaskkillPids(out)) pids.add(p);
    } catch {
      try { child.kill("SIGKILL"); } catch { /* already gone */ }
    }
  } else {
    try { child.kill("SIGKILL"); } catch { /* already gone */ }
  }
  const deadline = Date.now() + timeoutMs;
  await waitWithTimeout(exited, timeoutMs);
  if (platform === "win32") {
    while (Date.now() < deadline && [...pids].some((p) => isAlive(p))) {
      await sleep(pollMs);
    }
  }
}

/** Starts `command` and requires it to be running after a while (and with `cleanExit`, to end when asked). */
async function staysUp(what, command, args, cleanExit = false, quit = {}) {
  const log = join(mkdtempSync(join(tmpdir(), "ks-start-")), "app.log");
  const out = openSync(log, "w");
  const child = spawn(command, args, { stdio: ["ignore", out, out] });
  let exit = null;
  let onExited;
  const exited = new Promise((done) => { onExited = done; });
  child.on("exit", (code, signal) => { exit = signal ?? code; onExited(); });
  child.on("error", (e) => { exit = e.message; onExited(); });
  await sleep(ALIVE_MS);
  closeSync(out);
  const text = readFileSync(log, "utf8").slice(-4000);
  const problems = [];
  if (exit !== null) return [`${what} ended within ${ALIVE_MS / 1000} s (${exit})\n${text}`];
  console.log(`${what}: still running after ${ALIVE_MS / 1000} s`);
  if (cleanExit) problems.push(...(await quitProblems(what, child, exited, () => exit, quit)));
  // On Windows the launcher's children go too and must exit before uninstall touches the files.
  await stopProcessTree(child, exited);
  if (/Exception in thread "main"|NoClassDefFoundError|UnsatisfiedLinkError/.test(text)) problems.push(`${what} reports an error while starting\n${text}`);
  return problems;
}

const SELFTEST_EXIT = { 1: "it failed, or a required step did not run", 2: "bad arguments, or it did not start", 124: "it timed out" };

const appFor = (f, target, apps) => (apps && ["dmg", "msi", "exe"].includes(target.kind) ? apps.find((a) => a["file-infix"] === infixOf(f, apps)) : null);

/** Which desktop files (`{ f, target }`) to self-test, with each file's `{ app, required }` options, and missing-file problems. */
export function selfTestTargets(files, apps, o) {
  const problems = [];
  const tested = apps ? files.filter(({ f, target }) => appFor(f, target, apps)?.["self-test"] === true) : files;
  if (tested.length === 0) problems.push("no desktop file to self-test");
  if (apps) {
    const wantPlatform = (a) => {
      const hasMac = Boolean(a["mac-module"] || a.mac === true);
      const hasWin = Boolean(a["windows-module"] || a.windows === true);
      if (!o.only) return hasMac || hasWin;
      return ((o.only.includes("dmg") || o.only.includes("macos-arm64")) && hasMac)
        || ((o.only.includes("msi") || o.only.includes("exe") || o.only.includes("windows-x64")) && hasWin);
    };
    for (const a of apps.filter((x) => x["self-test"] === true && wantPlatform(x))) {
      if (!tested.some(({ f, target }) => appFor(f, target, apps) === a)) problems.push(`${a.name}: no desktop file to self-test`);
    }
  }
  const targets = tested.map(({ f, target }) => {
    const app = appFor(f, target, apps);
    return { f, target, opts: app ? { ...o, app: app["self-test-app"] ?? o.app, required: app["self-test-required"] ?? o.required } : o };
  });
  return { targets, problems };
}

/** Runs the built-in self-test of the installed DEV program `exe` (run-selftest.mjs, specs/self-test.md). */
export function selfTestProblems(what, exe, o, runner = fileURLToPath(new URL("./run-selftest.mjs", import.meta.url))) {
  const args = [runner, exe, ...["app", "required", "timeout", "shots", "alias-env"].flatMap((k) => (o[k] ? [`--${k}`, o[k]] : []))];
  const { status } = spawnSync(process.execPath, args, { stdio: ["ignore", "inherit", "inherit"] });
  return status === 0 ? [] : [`${what}: no KS_SELFTEST PASS: ${SELFTEST_EXIT[status] ?? `the runner ended with ${status}`}`];
}

// What is done with the installed program: [the evidence's name for it, (what, exe) => problems].
const startUse = (cleanExit, tray = isTrayApp()) => [
  `start, still running after 20 s${!cleanExit ? "" : tray && process.platform === "win32" ? ", a tray app: stays up until stopped" : ", ends when asked to"}`,
  (what, exe) => staysUp(what, exe, [], cleanExit, { tray, bundleId: tray && process.platform === "darwin" ? plist(dirname(dirname(dirname(exe))), "CFBundleIdentifier") : "" }),
];
const selfTestUse = (o) => ["self-test", (what, exe) => selfTestProblems(what, exe, o)];

/** Checks for an existing macOS app install or user app data dir that a launch could touch. */
export function findMacConflicts(name, {
  applicationsDir = "/Applications",
  appSupportDir = join(homedir(), "Library", "Application Support"),
  bundleName = name ? `${name}.app` : "",
  bundleId = "",
  exists = existsSync,
} = {}) {
  if (!name?.trim() && !bundleName?.trim()) return [];
  const conflicts = [];
  const checked = new Set();
  const check = (label, path) => {
    if (!path || checked.has(path)) return;
    checked.add(path);
    if (exists(path)) conflicts.push(`${label}: ${path}`);
  };
  if (applicationsDir && bundleName) check("existing app install", join(applicationsDir, bundleName));
  if (appSupportDir && name?.trim()) check("existing user app data", join(appSupportDir, name));
  if (appSupportDir && bundleId?.trim()) check("existing user app data", join(appSupportDir, bundleId));
  return conflicts;
}

/** Refuses to launch a macOS app when it is already installed or has existing user app data. */
export function assertNoMacConflicts(name, opts = {}) {
  const conflicts = findMacConflicts(name, opts);
  if (conflicts.length > 0) throw new Error(`Refusing to launch "${name}": ${conflicts.join("; ")}`);
}

/** Checks for an existing Windows install, user app data dir, or Uninstall registry entry. */
export function findWindowsConflicts(name, {
  programFiles = process.env.ProgramFiles ?? "",
  localAppData = process.env.LOCALAPPDATA ?? "",
  appData = process.env.APPDATA ?? "",
  exists = existsSync,
  ps = powershell,
  checkRegistry = process.platform === "win32",
} = {}) {
  if (!name?.trim()) return [];
  const conflicts = [];
  const checked = new Set();
  const check = (label, path) => {
    if (!path || checked.has(path)) return;
    checked.add(path);
    if (exists(path)) conflicts.push(`${label}: ${path}`);
  };
  if (programFiles) check("existing install dir", join(programFiles, name));
  if (localAppData) check("existing install/data dir", join(localAppData, name));
  if (appData) check("existing user app data", join(appData, name));
  if (checkRegistry) {
    const raw = ps(
      `$e = Get-ItemProperty ${UNINSTALL} -ErrorAction SilentlyContinue | Where-Object { $_.DisplayName -eq $env:KS_NAME } | Select-Object -First 1 DisplayName, InstallLocation; if ($null -eq $e) { 'null' } else { $e | ConvertTo-Json -Compress }`,
      { KS_NAME: name },
    );
    const entry = raw ? JSON.parse(raw) : null;
    if (entry) {
      conflicts.push(`existing Windows Uninstall registry entry for "${name}"${entry.InstallLocation ? ` (${entry.InstallLocation})` : ""}`);
    }
  }
  return conflicts;
}

/** Refuses to install/launch a Windows app when it is already installed or has existing user app data. */
export function assertNoWindowsConflicts(name, opts = {}) {
  const conflicts = findWindowsConflicts(name, opts);
  if (conflicts.length > 0) throw new Error(`Refusing to install/launch "${name}": ${conflicts.join("; ")}`);
}

async function startDmg(file, version, [, use], opts = {}) {
  const apps = mkdtempSync(join(tmpdir(), "ks-apps-"));
  try {
    const app = withDmg(file, (source, bundle) => {
      const productName = plist(source, "CFBundleName") || basename(bundle, ".app");
      const bundleId = plist(source, "CFBundleIdentifier");
      assertNoMacConflicts(productName, { bundleName: bundle, bundleId, ...opts });
      run("ditto", [source, join(apps, bundle)]);
      return join(apps, bundle);
    });
    const installed = plist(app, "CFBundleShortVersionString");
    console.log(`${basename(file)}: installed, reports ${installed}`);
    const problems = installed === installerWant(version, installed) ? [] : [`${basename(file)}: the installed app reports ${installed}`];
    return [...problems, ...(await use(basename(file), join(app, "Contents", "MacOS", plist(app, "CFBundleExecutable"))))];
  } finally {
    rmSync(apps, { recursive: true, force: true });
  }
}

const UNINSTALL = "@('HKLM:\\SOFTWARE\\Microsoft\\Windows\\CurrentVersion\\Uninstall\\*','HKLM:\\SOFTWARE\\WOW6432Node\\Microsoft\\Windows\\CurrentVersion\\Uninstall\\*','HKCU:\\SOFTWARE\\Microsoft\\Windows\\CurrentVersion\\Uninstall\\*')";

/** Keeps the actionable tail of an `msiexec /l*v` log (dropping trailing Property dumps). */
export function formatMsiLog(text, maxChars = 4000) {
  const lines = text
    .replace(/\r\n/g, "\n")
    .split("\n")
    .filter((l) => l.trim() && !/^(?:Property\([SC]\)|=== Logging (?:started|stopped))/.test(l));
  const body = (lines.length ? lines.join("\n") : text).trim();
  return body.length > maxChars ? body.slice(-maxChars) : body;
}

/** Reads an `msiexec` log file (UTF-8/ANSI or UTF-16LE) and formats its failure tail. */
export function readMsiLogTail(file, maxChars = 4000) {
  if (!existsSync(file)) return "";
  const raw = readFileSync(file);
  const text = raw.length >= 2 && raw[0] === 0xff && raw[1] === 0xfe
    ? raw.subarray(2).toString("utf16le")
    : raw.toString("utf8");
  return formatMsiLog(text, maxChars);
}

/** Removes what was installed, and requires Windows to list it no longer. */
export function uninstallWindows(file, kind, name, entry, ps = powershell) {
  if (kind === "msi") {
    const logDir = mkdtempSync(join(tmpdir(), "ks-msi-uninstall-"));
    const logFile = join(logDir, "uninstall.log");
    try {
      ps(
        "$p = Start-Process msiexec -ArgumentList '/x',('\"' + $env:KS_FILE + '\"'),'/qn','/norestart','/l*v',('\"' + $env:KS_LOG + '\"') -Wait -PassThru; if ($p.ExitCode -ne 0 -and $p.ExitCode -ne 3010) { throw \"msiexec ended with $($p.ExitCode)\" }",
        { KS_FILE: resolve(file), KS_LOG: logFile },
      );
    } catch (e) {
      const reason = `${e.stderr ?? ""}`.trim() || e.message;
      const tail = readMsiLogTail(logFile);
      throw new Error(tail ? `${reason}\nmsiexec log:\n${tail}` : reason);
    } finally {
      rmSync(logDir, { recursive: true, force: true });
    }
  } else {
    ps("Start-Process -FilePath $env:KS_UNINSTALL.Trim([char]34) -ArgumentList '/S' -Wait", { KS_UNINSTALL: entry.UninstallString ?? "" });
  }
  // An NSIS uninstaller goes on after it returns: wait for the entry to disappear.
  ps(`$until = (Get-Date).AddSeconds(60); do { $e = Get-ItemProperty ${UNINSTALL} -ErrorAction SilentlyContinue | Where-Object { $_.DisplayName -eq $env:KS_NAME }; if ($null -eq $e) { exit 0 }; Start-Sleep -Seconds 2 } while ((Get-Date) -lt $until); throw "Windows still lists $env:KS_NAME"`, { KS_NAME: name });
}

/** The run's record of what Windows did with the file (the evidence a beta is accepted on). */
export function evidenceTable(file, evidence) {
  return [`### Windows evidence: ${basename(file)}`, "", "| Check | Result |", "|---|---|", ...evidence.map(([what, ok]) => `| ${what} | ${ok ? "passed" : "**failed**"} |`), ""].join("\n");
}

function windowsEvidence(file, evidence, problems) {
  const table = evidenceTable(file, evidence);
  console.log(table);
  if (process.env.GITHUB_STEP_SUMMARY) appendFileSync(process.env.GITHUB_STEP_SUMMARY, `${table}\n`);
  return problems;
}

async function startWindows(file, kind, version, [label, use], opts = {}) {
  const name = readIdentity(file, kind).name;
  assertNoWindowsConflicts(name, opts);
  const evidence = [];
  const step = (what, found) => { evidence.push([what, found.length === 0]); return found; };
  if (kind === "msi") powershell("$p = Start-Process msiexec -ArgumentList '/i',('\"' + $env:KS_FILE + '\"'),'/qn','/norestart' -Wait -PassThru; if ($p.ExitCode -ne 0 -and $p.ExitCode -ne 3010) { exit 1 }", { KS_FILE: resolve(file) });
  else powershell("$p = Start-Process -FilePath $env:KS_FILE -ArgumentList '/S' -Wait -PassThru; if ($p.ExitCode -ne 0) { exit 1 }", { KS_FILE: resolve(file) });
  const entry = JSON.parse(powershell(`$e = Get-ItemProperty ${UNINSTALL} -ErrorAction SilentlyContinue | Where-Object { $_.DisplayName -eq $env:KS_NAME } | Select-Object -First 1 DisplayVersion, InstallLocation, UninstallString; if ($null -eq $e) { 'null' } else { $e | ConvertTo-Json -Compress }`, { KS_NAME: name }));
  if (!entry) return windowsEvidence(file, [["install", false]], [`${basename(file)}: installed, but Windows lists no program "${name}"`]);
  console.log(`${basename(file)}: installed, Windows reports ${entry.DisplayVersion}`);
  const problems = step("install, with the release's version", entry.DisplayVersion === installerWant(version, entry.DisplayVersion) ? [] : [`${basename(file)}: Windows reports the installed version ${entry.DisplayVersion}`]);
  // The program's own exe: the one in its folder that carries the product's name.
  const exe = powershell(
    "$dirs = @(\"$env:KS_DIR\".Trim([char]34), "+
    "(Join-Path $env:ProgramFiles $env:KS_NAME), (Join-Path $env:LOCALAPPDATA $env:KS_NAME)) | Where-Object { $_ -and (Test-Path -LiteralPath $_) }; " +
    "$all = $dirs | ForEach-Object { Get-ChildItem -LiteralPath $_ -Filter *.exe } | Where-Object { $_.Name -notmatch '^unins' }; " +
    "$best = @($all | Where-Object { $_.BaseName -eq $env:KS_NAME }) + @($all | Where-Object { $_.VersionInfo.ProductName -eq $env:KS_NAME }) + @($all); if ($best.Count) { $best[0].FullName }",
    { KS_NAME: name, KS_DIR: entry.InstallLocation ?? "" });
  problems.push(...step(label, exe ? await use(basename(file), exe) : [`${basename(file)}: no program file found after installing`]));
  let removal = [];
  try {
    uninstallWindows(file, kind, name, entry);
  } catch (e) {
    removal = [`${basename(file)}: does not uninstall: ${`${e.stderr ?? ""}`.trim() || e.message}`];
  }
  problems.push(...step("uninstall", removal));
  return windowsEvidence(file, evidence, problems);
}

async function startApk(file, previousFile, version, tag) {
  const adb = (...args) => run("adb", args, { timeout: 180_000 });
  const { id } = readIdentity(file, "apk");
  const problems = [];
  try { adb("uninstall", id); } catch { /* not installed */ }
  try {
    // Over the previous release first: Android takes the update only with the same key and a higher code.
    if (previousFile) adb("install", resolve(previousFile));
    adb("install", "-r", resolve(file));
  } catch (e) {
    const text = `${e.stdout ?? ""}${e.stderr ?? ""}` || e.message;
    if (text.includes("INSTALL_FAILED_NO_MATCHING_ABIS")) { console.log(`::notice::${basename(file)}: no native library for this emulator, not installed`); return []; }
    return [`${basename(file)} does not install${previousFile ? ` over ${basename(previousFile)}` : ""}: ${text.trim()}`];
  }
  const installed = /versionName=(\S+)/.exec(adb("shell", "dumpsys", "package", id))?.[1];
  console.log(`${basename(file)}: installed${previousFile ? ` over ${basename(previousFile)}` : ""}, Android reports ${installed}`);
  if (installed !== version) problems.push(`${basename(file)}: Android reports the installed version ${installed}, not ${version}`);
  const category = classify(basename(file), tag).platform === "google-tv" ? "LEANBACK_LAUNCHER" : "LAUNCHER";
  adb("logcat", "-c");
  try { adb("shell", "monkey", "-p", id, "-c", `android.intent.category.${category}`, "1"); } catch { problems.push(`${basename(file)}: no activity to start (${category})`); }
  await sleep(ALIVE_MS);
  let pid = "";
  try { pid = adb("shell", "pidof", id); } catch { /* not running */ }
  const crash = adb("logcat", "-d", "-b", "crash");
  if (!pid || crash.includes(id)) problems.push(`${basename(file)} does not stay running${crash ? `\n${crash.slice(-4000)}` : ""}`);
  else console.log(`${basename(file)}: running after ${ALIVE_MS / 1000} s`);
  adb("uninstall", id);
  return problems;
}

// ----- the commands -----

/**
 * The updater's address for an import. Node does not read TypeScript below a node_modules folder,
 * where an app that builds on its own computer has these tools: there a copy outside is used.
 */
export function importable(src, copyTo = () => mkdtempSync(join(tmpdir(), "ks-updater-"))) {
  if (!src.split(/[\\/]/).includes("node_modules")) return pathToFileURL(join(src, "appUpdate.ts")).href;
  const dir = copyTo();
  writeFileSync(join(dir, "package.json"), '{"type":"module"}\n');
  cpSync(src, join(dir, "src"), { recursive: true });
  return pathToFileURL(join(dir, "src", "appUpdate.ts")).href;
}

async function updaterModule(ref) {
  if (!ref) return import(importable(fileURLToPath(new URL("../src", import.meta.url))));
  const dir = mkdtempSync(join(tmpdir(), "ks-previous-utility-"));
  run("git", ["clone", "-q", "--depth", "1", "--branch", ref, "-c", "advice.detachedHead=false", KS_UTILITY, dir]);
  return import(pathToFileURL(join(dir, "typescript", "src", "appUpdate.ts")).href);
}

const json = (file) => JSON.parse(readFileSync(file, "utf8"));

/** A DEV build has no release yet: the one its files would make, for the updater to read. */
export function pretendRelease(dir, repo, tag) {
  return {
    tag_name: tag, draft: true, prerelease: false,
    assets: readdirSync(join(dir, "files")).map((name) => ({
      name, size: statSync(join(dir, "files", name)).size, digest: `sha256:${sha256(join(dir, "files", name))}`,
      browser_download_url: `https://github.com/${repo}/releases/download/${tag}/${name}`,
    })),
  };
}

export async function command(name, o) {
  if (!o.dir && name !== "published") throw new Error("--dir <the folder with files/ and meta/> is missing");
  if (o.assets && (name !== "published" || !o.dir)) throw new Error("--assets is for `published` with --dir only");
  if (o.rehearse && !["published", "baseline"].includes(name)) throw new Error("--rehearse is for `published` and `baseline` only");
  const [owner, repoName] = o.repo.split("/");
  const repo = { owner, name: repoName };
  const filesDir = o.dir ? join(o.dir, "files") : null;
  const meta = (f) => join(o.dir, "meta", f);
  const signatureText = () => (existsSync(meta("SHA256SUMS.sig")) ? readFileSync(meta("SHA256SUMS.sig"), "utf8") : null);
  const fileNames = () => (filesDir && existsSync(filesDir) ? readdirSync(filesDir) : [...parseSums(readFileSync(meta("SHA256SUMS"), "utf8")).keys()]);
  const all = () => fileNames().filter((f) => f !== "SHA256SUMS").map((f) => ({ f, target: classify(f, o.tag) })).filter((x) => x.target);
  const wanted = () => all().filter((x) => !o.only || o.only.includes(x.target.kind) || o.only.includes(x.target.platform));
  // Several desktop apps in one release: which one a file is for, and a release as that app sees it.
  const apps = o.apps ? parseApps(o.apps) : null;
  const mine = (app) => (r) => (app ? appRelease(r, apps, app) : r);
  const api = (path) => JSON.parse(run("gh", ["api", path]));
  const releases = () => (o.dir && existsSync(meta("releases.json")) ? json(meta("releases.json")) : api(`repos/${o.repo}/releases?per_page=100`));
  const previousFile = (f) => (o.previous && existsSync(join(o.previous, f)) ? join(o.previous, f, readdirSync(join(o.previous, f))[0] ?? "") : null);
  /** What publishing would make of the draft (a rehearsal's has a stand-in tag). */
  const asPublished = () => ({ ...json(meta("release.json")), tag_name: o.tag, draft: false });
  const problems = [];
  const attempt = async (what, step) => {
    try { problems.push(...(await step())); } catch (e) { problems.push(`${what} could not be checked: ${`${e.stderr ?? ""}`.trim() || e.message}`); }
  };

  if (name === "files") {
    problems.push(...sumProblems(o.dir));
    if (existsSync(meta("release.json"))) {
      const release = json(meta("release.json"));
      if (!release.draft) problems.push("the release is not a draft");
      if (release.prerelease) problems.push("the release is marked as a pre-release");
      problems.push(...assetProblems(release, readFileSync(meta("SHA256SUMS"), "utf8"), signatureText()));
    }
    if (all().length === 0) problems.push("no installable file in the release");
    for (const { f, target } of all()) if (target.platform === "macos-x64" || /\.dmg$/i.test(f) && /universal/i.test(f)) problems.push(`${f}: macOS builds are Apple silicon (arm64) only`);
  } else if (name === "updater") {
    const updater = await updaterModule();
    const release = existsSync(meta("release.json")) ? json(meta("release.json")) : pretendRelease(o.dir, o.repo, o.tag);
    const list = releases();
    problems.push(...builtVersionProblems(updater, o.version));
    const modules = new Map();
    for (const { f, target } of all().filter((x) => x.target.kind !== "aab")) {
      await attempt(`${f}: the updater`, async () => {
        const app = appFor(f, target, apps);
        const own = mine(app);
        const previous = previousRelease(list, o.version, target, updater, own);
        const found = updaterProblems(updater, own(release), list.map(own), repo, target, f, o.version, previous?.version ?? null, "this updater");
        if (app?.former) found.push(...formerCopyProblems(updater, release, list, repo, target, f, app));
        const ref = /Built on ks-utility (v\d+\.\d+\.\d+)/.exec(previous?.release.body ?? "")?.[1];
        if (!previous) console.log(`${f}: first release for ${target.platform}`);
        else if (!ref) console.log(`::notice::${previous.release.tag_name} does not record its ks-utility version: only this updater was asked`);
        else {
          if (!modules.has(ref)) modules.set(ref, await updaterModule(ref));
          found.push(...updaterProblems(modules.get(ref), own(release), list.map(own), repo, target, f, o.version, previous.version, `the updater of ${previous.release.tag_name} (ks-utility ${ref})`));
        }
        if (found.length === 0) console.log(`${f}: offered${previous ? ` to ${previous.version}` : ""}`);
        return found;
      });
    }
  } else if (name === "previous") {
    const updater = await updaterModule();
    const list = releases();
    for (const { f, target } of wanted()) {
      await attempt(`${f}: the previous release`, async () => {
        const previous = previousRelease(list, o.version, target, updater, mine(appFor(f, target, apps)));
        if (!previous) { console.log(`${f}: no previous release`); return []; }
        const dir = join(o.previous, f);
        mkdirSync(dir, { recursive: true });
        run("gh", ["release", "download", previous.release.tag_name, "--repo", o.repo, "--pattern", previous.asset, "--dir", dir, "--clobber"]);
        console.log(`${f}: previous is ${previous.release.tag_name} / ${previous.asset}`);
        return [];
      });
    }
  } else if (name === "identity") {
    const renamedFrom = o["renamed-from"] !== undefined ? parseRenamedFrom(o["renamed-from"]) : null;
    if (wanted().length === 0) problems.push("no file of this runner's kinds in the release");
    for (const { f, target } of wanted()) {
      const app = appFor(f, target, apps);
      await attempt(f, async () => fileProblems(join(filesDir, f), target.kind, o.version, previousFile(f), o.cert, app, o.report, renamedFrom));
    }
  } else if (name === "start") {
    for (const { f, target } of wanted()) {
      const file = join(filesDir, f);
      if (target.kind === "apk") await attempt(f, () => startApk(file, previousFile(f), o.version, o.tag));
      else if (target.kind === "dmg") await attempt(f, () => startDmg(file, o.version, startUse(o["clean-exit"])));
      else if (target.kind === "msi" || target.kind === "exe") await attempt(f, () => startWindows(file, target.kind, o.version, startUse(o["clean-exit"])));
    }
  } else if (name === "selftest") {
    if (!o.app || !o.required) throw new Error("--app and --required are needed");
    const files = wanted().filter((x) => ["dmg", "msi", "exe"].includes(x.target.kind));
    const { targets, problems: missing } = selfTestTargets(files, apps, o);
    problems.push(...missing);
    for (const { f, target, opts } of targets) {
      const file = join(filesDir, f);
      await attempt(f, async () => {
        // A production build holds no self-test, and one is never run on a production app's data.
        const { name: product } = readIdentity(file, target.kind);
        if (!/\bDEV\b/.test(product ?? "")) return [`${f}: "${product}" is not a DEV build; the self-test runs only on one`];
        return target.kind === "dmg" ? startDmg(file, o.version, selfTestUse(opts)) : startWindows(file, target.kind, o.version, selfTestUse(opts));
      });
    }
  } else if (name === "unchanged") {
    const id = json(meta("release.json")).id;
    const release = api(`repos/${o.repo}/releases/${id}`);
    if (!release.draft) problems.push("the release is no longer a draft");
    if (release.tag_name !== o.tag) problems.push(`the draft is for ${release.tag_name}, not ${o.tag}`);
    problems.push(...assetProblems(release, readFileSync(meta("SHA256SUMS"), "utf8"), signatureText()));
  } else if (name === "baseline") {
    const release = o.rehearse ? asPublished() : api(`repos/${o.repo}/releases/tags/${o.tag}`);
    // A run again keeps the first record: counts taken later would hide real downloads.
    if ((release.assets ?? []).some((a) => a.name === BASELINE)) console.log(`${o.tag} already has ${BASELINE}`);
    else {
      const updater = await updaterModule();
      // The releases as the checks saw them, before this one was published.
      const list = releases();
      const downloaded = all().flatMap(({ f, target }) => {
        const previous = previousRelease(list, o.version, target, updater, mine(appFor(f, target, apps)));
        return previous ? [{ release: previous.release.tag_name, file: previous.asset }] : [];
      });
      const text = `${JSON.stringify(downloadBaseline(release, downloaded), null, 2)}\n`;
      writeFileSync(meta(BASELINE), text);
      if (!o.rehearse) run("gh", ["release", "upload", o.tag, meta(BASELINE), "--repo", o.repo]);
      console.log(text);
    }
  } else if (name === "published" && o.rehearse) {
    // `publish` marks a plain tag as the latest and leaves the latest alone for a platform's.
    const latest = /^v\d/.test(o.tag) ? { tag_name: o.tag } : api(`repos/${o.repo}/releases/latest`);
    problems.push(...publishedProblems(asPublished(), latest, o.tag, releases()));
  } else if (name === "published") {
    // GitHub's lists can lag a few seconds behind the change.
    const plain = /^v\d/.test(o.tag);
    for (let tries = 0; ; tries++) {
      const release = api(`repos/${o.repo}/releases/tags/${o.tag}`);
      const allReleases = releases();
      let latest = null;
      try {
        latest = api(`repos/${o.repo}/releases/latest`);
      } catch (e) {
        const is404 = /HTTP 404|\bNot Found\b/i.test(`${e.stderr ?? ""}\n${e.message ?? ""}`);
        if (!(is404 && !plain && !hasOtherReleaseKinds(o.tag, allReleases))) throw e;
      }
      const found = publishedProblems(release, latest, o.tag, allReleases);
      if (o.assets) {
        // What everybody gets for this tag is the verified release, with the verified files and our signature.
        const { id } = json(meta("release.json"));
        if (release.id !== id) found.push(`the public release of ${o.tag} is ${release.id}, not the verified ${id}`);
        found.push(...assetProblems(release, readFileSync(meta("SHA256SUMS"), "utf8"), readFileSync(meta(SIGNATURE), "utf8")));
      }
      if (found.length === 0 || tries >= 5) { problems.push(...found); break; }
      await sleep(10_000);
    }
  } else throw new Error(`unknown command ${name}`);
  return problems;
}

export const BASELINE = "download-baseline.json";

/**
 * The release's download-baseline.json: `files` holds each file's count right after publishing,
 * which the suite's download report takes off; `earlier` the files of earlier releases this run
 * downloaded once each (`downloaded`: a {release, file} per download).
 */
export function downloadBaseline(release, downloaded, now = new Date()) {
  const files = Object.fromEntries(
    (release.assets ?? []).filter((a) => a.name !== BASELINE).map((a) => [a.name, a.download_count ?? 0]),
  );
  const earlier = new Map();
  for (const d of downloaded) {
    const key = `${d.release}/${d.file}`;
    earlier.set(key, { ...d, count: (earlier.get(key)?.count ?? 0) + 1 });
  }
  return { tag: release.tag_name, recordedAt: now.toISOString(), files, earlier: [...earlier.values()] };
}

function hasOtherReleaseKinds(tag, allReleases) {
  if (!Array.isArray(allReleases) || !allReleases.length) return true;
  const prefix = /^([a-z-]+-)?v\d/.exec(tag)?.[1] ?? "";
  return allReleases.some((r) => {
    const t = r?.tag_name;
    if (!t || r.draft || r.prerelease) return false;
    const otherPrefix = /^([a-z-]+-)?v\d/.exec(t)?.[1] ?? "";
    return otherPrefix !== prefix;
  });
}

/**
 * After publishing: not a draft or pre-release; a plain tag is the latest. A platform tag is not
 * allowed to be latest when the repository also has plain or other-platform releases; when a
 * repository ships only that one platform (e.g. Kavach Vault `android-v*`), latest is accepted.
 */
export function publishedProblems(release, latest, tag, allReleases) {
  const problems = [];
  if (release.draft) problems.push(`${tag} is still a draft`);
  if (release.prerelease) problems.push(`${tag} is marked as a pre-release`);
  const plain = /^v\d/.test(tag);
  if (plain && latest?.tag_name !== tag) problems.push(`the latest release is ${latest?.tag_name ?? "none"}, not ${tag}`);
  if (!plain && latest?.tag_name === tag && hasOtherReleaseKinds(tag, allReleases)) problems.push(`${tag} is one platform's release, but is marked latest`);
  return problems;
}

async function main(argv) {
  const [name, ...rest] = argv;
  const o = {};
  for (let i = 0; i < rest.length; i++) {
    const key = rest[i].replace(/^--/, "");
    if (key === "report" || key === "clean-exit" || key === "rehearse" || key === "assets") o[key] = true;
    else {
      if (i + 1 >= rest.length) {
        console.error(`missing value for --${key}`);
        return 2;
      }
      o[key] = rest[++i];
    }
  }
  o.only = o.only?.split(",");
  if (!name || !o.repo || !o.tag || !/^\d+\.\d+\.\d+$/.test(o.version ?? "")) {
    console.error("usage: release-verify.mjs <command> --repo <owner/name> --tag <tag> --version <X.Y.Z> [--dir <dir>] [--previous <dir>] [--only <kinds>] [--cert <sha256>] [--apps <JSON>] [--renamed-from <names>] [--rehearse] [--assets] [--report]");
    return 2;
  }
  if (o["renamed-from"] !== undefined) {
    try { parseRenamedFrom(o["renamed-from"]); } catch (e) {
      console.error(`::error::release-verify ${name}: ${e.message}`);
      return 2;
    }
  }
  let problems;
  try { problems = await command(name, o); } catch (e) { problems = [`${name} could not run: ${e.message}`]; }
  const level = o.report ? "warning" : "error";
  for (const p of problems) console.log(`::${level}::release-verify ${name}: ${p.replaceAll("%", "%25").replaceAll("\r", "").replaceAll("\n", "%0A")}`);
  console.log(`release-verify ${name}: ${problems.length ? `${problems.length} problem(s)${o.report ? " (DEV build: reported only)" : ""}` : "OK"}.`);
  return problems.length && !o.report ? 1 : 0;
}

if (process.argv[1] && realpathSync(fileURLToPath(import.meta.url)) === realpathSync(process.argv[1])) process.exit(await main(process.argv.slice(2)));
