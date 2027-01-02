#!/usr/bin/env node
// Builds the Mac and Windows packages of a release on our own computers (D111, specs/own-build.md):
// the Mac this runs on, and a Windows PC over SSH at the same time. What differs between the apps is
// in the app's release-build.json. Node's standard library, plus git, gh, cargo, tar, ssh and scp.
//
//   node release-build.mjs <command> [--config release-build.json] [--repo-dir <app's checkout>] ...
//
//   preflight        May this commit be built here? [--commit <sha>] [--win-host <ssh name>]
//   plan             Prints the steps. --version <X.Y.Z> [--variant prod|dev]
//   build            --version <X.Y.Z> [--commit <sha>] [--platform mac|windows|all] [--variant dev,prod]
//                    [--work <new folder>] [--win-host win-test] [--keychain ks-release] [--ref-app <app>]
//                    [--cargo-home <dir>] [--win-cargo-home <dir>] [--gradle-home <dir>] [--win-gradle-home <dir>]
//                    [--win-target-cache <dir>] [--no-target-cache]
//   warm-cache       Compiles on Windows only to fill the kept third-party code. [--variant prod|dev]
//   rehearse         Everything of a release that can be tried without building or publishing:
//                    --version <X.Y.Z> [--platform ...] [--win-host ...] [--keychain ...] [--no-signing]
//                    --at-github: only what GitHub does (no computer, no key), as own-release-publish.yml
//   checksums        --files <dir> --meta <dir>
//   record-status    Pins the files to the commit's tree on GitHub. --commit <sha> --files <dir> --meta <dir>
//   check-pre-tag    Is the device round there for this tree? --commit <sha> --platforms mac,windows
//   upload-draft     --tag <tag> --title <title> --notes <file> --files <dir> --meta <dir> [--target <sha>]
//   verify-draft     --tag <tag> --files <dir> [--platform mac|windows|all] [--sha <sha>]
//   check-workflows  --run <run.json> [--expected-sha <sha>]
//
// For own-release-publish.yml; the draft is found once and then addressed by its number (release.json):
//   fetch-draft      --repo <owner/name> --tag <tag> --files <new folder> --meta <dir>
//   attach-signature --repo <owner/name> --meta <dir with release.json and SHA256SUMS.sig>
//   publish-draft    --repo <owner/name> --tag <tag> --sha <the checked commit> --meta <dir>
//
// (`worker` and `windows` are the two halves `build` starts itself.) Never prints a key or a password.

import { execFileSync, spawn, spawnSync } from "node:child_process";
import { copyFileSync, cpSync, createWriteStream, existsSync, lstatSync, mkdirSync, mkdtempSync, readFileSync, readdirSync, realpathSync, renameSync, rmSync, statSync, statfsSync, symlinkSync, unlinkSync, writeFileSync } from "node:fs";
import { homedir, tmpdir } from "node:os";
import { basename, dirname, join, posix, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { CHECKED_LOCK_MARKER, TARGET_CACHE_KEEP, TARGET_CACHE_MARKER, assertDedicatedReleaseCargoHome, computeTargetCacheKey, forgetCheckedLock, lockHash, ownCrates, pruneTargetCacheDirs, rememberCheckedLock, verifyCargoCrateCache, writeTargetCacheMarker } from "./cargo-cache.mjs";
import { FFMPEG_CACHE_KEEP, populateFfmpegCacheDir, prepareReleaseFfmpegCache, pruneFfmpegCacheDirs } from "./ffmpeg-cache.mjs";
import { GIT_OID_HEX_SRC } from "./git-oid.mjs";
import { DEFAULT_KEYCHAIN, captureAndVerifyKeychainPassword, preflightMacSigningCert, resolveKeychainSigningIdentity, verifyInstalledAppCert, withSigningKeychain } from "./mac-keychain.mjs";
import { attachSignature, checkPreTagDeviceRound, checkReferencedWorkflows, fetchDraft, normalizeHex, publishDraft, recordReleaseFilesStatus, sha256File, uploadDraftRelease, verifyDistForTree, verifyDraftDir, verifyOwnBuildFiles, writeChecksums } from "./release-files.mjs";
import { parseApps, parseRenamedFrom } from "./desktop-apps.mjs";
import { parseSums } from "./release-verify.mjs";
import { isSafeRemoteBuildDir, unlinkLink } from "./remove-build-folder.mjs";

export { isSafeRemoteBuildDir };

export const MIN_FREE_DISK_BYTES = 20 * 1024 * 1024 * 1024; // 20 GB
export const MIN_BATTERY_PERCENT = 50;
export const REMOTE_BUILD_ROOT = "C:/ks-release-build";
export const DEFAULT_WIN_HOST = "win-test";
const GIT_BASH_WIN = "C:\\Program Files\\Git\\bin\\bash.exe";
const TOOL = fileURLToPath(import.meta.url);
const VERIFY = join(dirname(TOOL), "release-verify.mjs");
const VARIANTS = ["dev", "prod"];
const PLATFORMS = ["mac", "windows"];
/** release-verify.mjs's name of each platform's files. */
const VERIFY_KIND = { mac: "macos-arm64", windows: "windows-x64" };

// ----- the app's release-build.json -----

const PLACEHOLDERS = new Set(["version", "variant", "target", "out", "file", "bundle", "identity"]);
const SECTIONS = ["prepare", "compile", "mac.bundle", "mac.sign", "mac.package", "windows.package"];

const TAKEN_INFIX = new Set(["macos", "windows", "android", "google", "googletv", "tv", "x64", "x86", "amd64", "intel", "arm64", "aarch64", "apple", "universal", "dev", "setup", "install"]);
const MULTI_APP_KEYS = ["app", "name", "fileInfix", "bundleId", "former", "renamedFrom", "ownFilesSince", "files", "mac", "steps"];

/** Goes into a path or a command: names of letters, digits, `_`, `-` and `.`, with `/` between them, and never up. */
const isPlainPath = (path) => typeof path === "string" && /^[\w.-]+(?:\/[\w.-]+)*$/.test(path) && !/(?:^|\/)\.{2,}(?:\/|$)/.test(path);
const PLAIN = "a plain path inside the repository (letters, digits, _ - . and /, without ..)";

/** Whether a release-build.json builds two or more desktop apps from one tag. */
export const isMultiApp = (c) => Array.isArray(c?.apps);

const cacheIdOf = (c) => c.app || String(c.repo ?? "").split("/")[1] || "app";

/** Returns normalized app entries (always an array: 1 item for single-app, >= 2 for multi-app). */
export function appsOf(config) {
  if (!isMultiApp(config)) return [{ ...config, fileInfix: "" }];
  const shared = {
    repo: config.repo,
    cargo: config.cargo,
    ...(config.gradle !== undefined ? { gradle: config.gradle } : {}),
    ...(config.submodules !== undefined ? { submodules: config.submodules } : {}),
    ...(config.target !== undefined ? { target: config.target } : {}),
  };
  return config.apps.map((entry) => ({
    ...shared,
    ...entry,
    fileInfix: entry.fileInfix ?? "",
  }));
}

/** Converts a multi-app release-build.json into the JSON array expected by release-verify.mjs --apps (null for single-app). */
export function desktopAppsForVerify(config) {
  if (!isMultiApp(config)) return null;
  return config.apps.map((a) => ({
    name: a.name,
    "file-infix": a.fileInfix ?? "",
    ...(a.files?.mac ? { mac: true } : {}),
    ...(a.files?.windows ? { windows: true } : {}),
    ...(a.bundleId ? { "bundle-id": a.bundleId } : {}),
    ...(a.former === true ? { former: true } : {}),
    ...(a.renamedFrom !== undefined ? { "renamed-from": a.renamedFrom } : {}),
    ...(a.ownFilesSince !== undefined ? { "own-files-since": a.ownFilesSince } : {}),
  }));
}

function validateFilesConfig(files, prefix, problems) {
  const platforms = PLATFORMS.filter((p) => files?.[p]);
  if (!platforms.length) problems.push(`${prefix}: at least one of mac and windows`);
  for (const p of platforms) for (const v of VARIANTS) {
    if (!/^[\w.-]*\{version\}[\w.-]*$/.test(files[p][v] ?? "")) problems.push(`${prefix}.${p}.${v}: a file name with {version}`);
  }
  return platforms;
}

function validateMacConfig(mac, prefix, problems) {
  for (const v of VARIANTS) if (!/\.app$/.test(mac?.bundle?.[v] ?? "") || !isPlainPath(mac.bundle[v].replace(/^\{target\}\//, "").replaceAll(" ", "_"))) {
    problems.push(`${prefix}.bundle.${v}: the .app, a plain path (spaces are allowed), {target}/ in front where it is there`);
  }
  if (!/^\/Applications\/\w[\w. -]*\.app$/.test(mac?.installed ?? "")) problems.push(`${prefix}.installed: the released app in /Applications, whose certificate must be the same`);
  if (mac?.firstSigned !== undefined) {
    const fs = mac.firstSigned;
    if (!fs || typeof fs !== "object" || Array.isArray(fs)) problems.push(`${prefix}.firstSigned: an object with version, previousVersion and reason`);
    else {
      for (const key of Object.keys(fs)) if (!["version", "previousVersion", "reason"].includes(key)) problems.push(`${prefix}.firstSigned.${key}: unknown`);
      if (!/^\d+\.\d+\.\d+$/.test(fs.version ?? "")) problems.push(`${prefix}.firstSigned.version: X.Y.Z`);
      if (!/^\d+\.\d+\.\d+$/.test(fs.previousVersion ?? "")) problems.push(`${prefix}.firstSigned.previousVersion: X.Y.Z`);
      if (typeof fs.reason !== "string" || !fs.reason.trim()) problems.push(`${prefix}.firstSigned.reason: a non-empty explanation`);
    }
  }
}

function validateStepsConfig(stepsObj, platforms, prefix, problems) {
  const before = problems.length;
  if (!stepsObj?.compile?.length) problems.push(`${prefix}.compile: at least one step`);
  for (const [section, steps] of Object.entries(stepsObj ?? {})) {
    if (!SECTIONS.includes(section)) { problems.push(`${prefix}.${section}: not one of ${SECTIONS.join(", ")}`); continue; }
    if (!Array.isArray(steps)) { problems.push(`${prefix}.${section}: a list`); continue; }
    steps.forEach((s, i) => {
      const at = `${prefix}.${section}[${i}]`;
      if (!Array.isArray(s?.run) || !s.run.length || s.run.some((a) => typeof a !== "string")) { problems.push(`${at}.run: a list of words`); return; }
      if (s.variant !== undefined && !VARIANTS.includes(s.variant)) problems.push(`${at}.variant: dev or prod`);
      if (s.platform !== undefined && !PLATFORMS.includes(s.platform)) problems.push(`${at}.platform: mac or windows`);
      if (s.in !== undefined && !isPlainPath(s.in)) problems.push(`${at}.in: ${PLAIN}`);
      for (const key of Object.keys(s)) if (!["run", "variant", "platform", "in", "warm", "rehearse", "beside"].includes(key)) problems.push(`${at}.${key}: unknown`);
      if (s.beside !== undefined && (section !== "compile" || !Array.isArray(s.beside) || !s.beside.length || s.beside.some((f) => typeof f !== "string" || !/^\w[\w.-]*$/.test(f)))) problems.push(`${at}.beside: the names of the programs it makes, in a compile step`);
      for (const [, name] of s.run.join(" ").matchAll(/\{([a-z]+)\}/g)) {
        if (!PLACEHOLDERS.has(name)) problems.push(`${at}: unknown placeholder {${name}}`);
        else if (name === "identity" && section !== "mac.sign") problems.push(`${at}: {identity} is for mac.sign only, where the key is unlocked`);
      }
    });
  }
  if (before === problems.length && stepsObj?.compile?.length && Array.isArray(stepsObj.compile)) {
    const validEntries = Object.entries(stepsObj).every(([sec, st]) => SECTIONS.includes(sec) && Array.isArray(st) && st.every((s) => Array.isArray(s?.run)));
    if (validEntries) {
      for (const platform of platforms) for (const variant of VARIANTS) {
        if (stepsOf({ steps: stepsObj }, "compile", { platform, variant }).every((s) => s.beside)) {
          problems.push(`${prefix}.compile: no step makes the app itself for ${platform} ${variant}`);
        }
      }
    }
  }
}

/** What is wrong with a release-build.json, one line each. */
export function configProblems(c) {
  const problems = [];
  if (!c || typeof c !== "object" || Array.isArray(c)) return ["it is not an object"];
  if (!/^[\w.-]+\/[\w.-]+$/.test(c.repo ?? "")) problems.push("repo: <owner>/<name>");
  for (const key of ["lock", "manifest"]) if (!isPlainPath(c.cargo?.[key])) problems.push(`cargo.${key}: ${PLAIN}`);
  for (const [name, path] of [["cargo.config", c.cargo?.config], ["target", c.target]]) if (path !== undefined && !isPlainPath(path)) problems.push(`${name}: ${PLAIN}`);
  if (c.cargo?.cleanOwn !== undefined && typeof c.cargo.cleanOwn !== "boolean") problems.push("cargo.cleanOwn: true or false");
  if (c.submodules !== undefined && typeof c.submodules !== "boolean") problems.push("submodules: true or false");
  if (c.gradle !== undefined) {
    if (!c.gradle || typeof c.gradle !== "object" || Array.isArray(c.gradle)) problems.push("gradle: an object");
    else {
      for (const key of Object.keys(c.gradle)) if (key !== "isolatedHome") problems.push(`gradle.${key}: unknown`);
      if (c.gradle.isolatedHome !== undefined && typeof c.gradle.isolatedHome !== "boolean") problems.push("gradle.isolatedHome: true or false");
    }
  }
  for (const key of Object.keys(c)) if (!["app", "repo", "cargo", "gradle", "submodules", "target", "files", "mac", "steps", "renamedFrom", "apps"].includes(key)) problems.push(`${key}: unknown`);

  if (c.apps !== undefined) {
    if (c.app !== undefined && !/^[a-z][a-z0-9-]*$/.test(c.app)) problems.push("app: a name of small letters, digits and dashes");
    for (const mixed of ["files", "mac", "steps", "renamedFrom"]) if (c[mixed] !== undefined) problems.push(`${mixed}: cannot be combined with apps`);
    if (!Array.isArray(c.apps) || c.apps.length < 2) {
      problems.push("apps: list two or more apps (one app omits apps)");
      return problems;
    }
    const seen = new Map();
    const unique = (what, value, at) => {
      const key = `${what}\0${value}`;
      if (seen.has(key)) problems.push(`${at}: duplicate ${what} "${value}"`);
      seen.set(key, true);
    };
    let formers = 0;
    c.apps.forEach((a, i) => {
      const at = `apps[${i}]`;
      if (!a || typeof a !== "object" || Array.isArray(a)) { problems.push(`${at}: it is not an object`); return; }
      for (const key of Object.keys(a)) if (!MULTI_APP_KEYS.includes(key)) problems.push(`${at}.${key}: unknown`);
      if (!/^[a-z][a-z0-9-]*$/.test(a.app ?? "")) problems.push(`${at}.app: a name of small letters, digits and dashes`);
      else unique("app", a.app, at);
      if (typeof a.name !== "string" || !a.name.trim()) problems.push(`${at}.name: non-empty production display name`);
      else if (/\bDEV\b/i.test(a.name)) problems.push(`${at}.name: give the production name; a DEV build adds " DEV" itself`);
      else unique("name", a.name, at);
      const infix = a.fileInfix ?? "";
      if (typeof infix !== "string") problems.push(`${at}.fileInfix: text`);
      else {
        if (infix && (!/^[a-z0-9]+(-[a-z0-9]+)*$/.test(infix) || infix.split("-").some((w) => TAKEN_INFIX.has(w)))) {
          problems.push(`${at}.fileInfix: "${infix}" is lower-case words that name no platform, architecture or DEV build`);
        }
        unique("fileInfix", infix, at);
      }
      if (a.former !== undefined && typeof a.former !== "boolean") problems.push(`${at}.former: true or false`);
      if (a.former === true) formers++;
      for (const k of ["renamedFrom", "ownFilesSince"]) if (a[k] !== undefined && a.former !== true) problems.push(`${at}.${k}: belongs to the former app only (former: true)`);
      if (a.renamedFrom !== undefined) {
        try { parseRenamedFrom(a.renamedFrom); } catch (e) { problems.push(`${at}.renamedFrom: ${e.message}`); }
      }
      if (a.ownFilesSince !== undefined && !/^(mac-|windows-)?v\d+\.\d+\.\d+$/.test(a.ownFilesSince)) {
        problems.push(`${at}.ownFilesSince: tag of the first release whose copies take only their own file`);
      }
      const platforms = validateFilesConfig(a.files, `${at}.files`, problems);
      for (const p of platforms) for (const v of VARIANTS) {
        const template = a.files?.[p]?.[v];
        if (typeof template === "string" && template.includes("{version}")) unique(`file`, template.replaceAll("{version}", "0.0.0"), at);
      }
      if (a.files?.mac) {
        if (typeof a.bundleId !== "string" || !/^com\.ks\.[a-z0-9.-]+$/.test(a.bundleId) || /\.(dev|debug)$/.test(a.bundleId)) {
          problems.push(`${at}.bundleId: production bundle ID com.ks.<app> (required for macOS)`);
        } else unique("bundleId", a.bundleId, at);
        validateMacConfig(a.mac, `${at}.mac`, problems);
        if (typeof a.mac?.installed === "string") unique("mac.installed", a.mac.installed, at);
        for (const v of VARIANTS) if (typeof a.mac?.bundle?.[v] === "string") unique(`mac.bundle.${v}`, a.mac.bundle[v], at);
      } else if (a.bundleId !== undefined) {
        if (typeof a.bundleId !== "string" || !/^com\.ks\.[a-z0-9.-]+$/.test(a.bundleId) || /\.(dev|debug)$/.test(a.bundleId)) {
          problems.push(`${at}.bundleId: production bundle ID com.ks.<app>`);
        } else unique("bundleId", a.bundleId, at);
      }
      validateStepsConfig(a.steps, platforms, `${at}.steps`, problems);
    });
    if (formers > 1) problems.push('only one app can be "former"');
    if (!problems.length) {
      try { parseApps(JSON.stringify(desktopAppsForVerify(c))); } catch (e) { problems.push(`desktop-apps: ${e.message.split("\n").join("; ")}`); }
    }
    return problems;
  }

  if (!/^[a-z][a-z0-9-]*$/.test(c.app ?? "")) problems.push("app: a name of small letters, digits and dashes");
  const platforms = validateFilesConfig(c.files, "files", problems);
  if (c.files?.mac) validateMacConfig(c.mac, "mac", problems);
  if (c.renamedFrom !== undefined && typeof c.renamedFrom !== "string") problems.push("renamedFrom: the app's earlier names, with commas between");
  validateStepsConfig(c.steps, platforms, "steps", problems);
  return problems;
}

/** The app's release-build.json, checked. */
export function loadConfig(file) {
  let config;
  try { config = JSON.parse(readFileSync(file, "utf8")); } catch (e) { throw new Error(`${file} cannot be read: ${e.message}`); }
  const problems = configProblems(config);
  if (problems.length) throw new Error(`${file}: ${problems.join("; ")}`);
  return config;
}

const appsOnPlatform = (config, platform) => appsOf(config).filter((a) => a.files?.[platform]);

const platformsOf = (config, platform = "all") => {
  const has = PLATFORMS.filter((p) => appsOf(config).some((a) => a.files?.[p]));
  if (platform === "all") return has;
  if (!has.includes(platform)) throw new Error(`${cacheIdOf(config)} has no ${platform} package`);
  return [platform];
};

export const fileName = (config, platform, variant, version) => config.files[platform][variant].replaceAll("{version}", version);

/** The packages a release of `tag` must hold (other files may stand beside them). */
export function expectedPrimaryFiles(config, tag, platform = "all", variant = "prod") {
  const m = /^(?:(mac|windows)-)?v(\d+\.\d+\.\d+)$/.exec(tag ?? "");
  if (!m) throw new Error(`invalid release tag: ${tag}`);
  const wantPlatforms = platformsOf(config, m[1] ?? platform);
  const out = [];
  for (const app of appsOf(config)) {
    for (const p of wantPlatforms) {
      if (app.files?.[p]) out.push(fileName(app, p, variant, m[2]));
    }
  }
  return out;
}

/** The steps of a section for this build, with the placeholders filled in. */
export function stepsOf(config, section, { platform, variant, warm = false }, values = null) {
  return (config.steps[section] ?? [])
    .filter((s) => (!s.variant || s.variant === variant) && (!s.platform || s.platform === platform) && !(warm && s.warm === false))
    .map((s) => ({
      in: s.in ?? ".",
      rehearse: s.rehearse === true,
      ...(s.beside ? { beside: s.beside } : {}),
      run: values ? s.run.map((a) => a.replace(/\{([a-z]+)\}/g, (_, name) => {
        if (values[name] === undefined) throw new Error(`{${name}} has no value in ${section}`);
        return values[name];
      })) : s.run,
    }));
}

// ----- may this computer build now? -----

/**
 * The battery rule:
 *   - AC power: OK.
 *   - On battery with >= 50%: OK, prints one line with the percentage.
 *   - On battery with < 50% or unreadable percentage: STOP.
 */
export function checkPowerStatus(power, minBatteryPercent = MIN_BATTERY_PERCENT) {
  if (!power || typeof power !== "object") {
    return { ok: false, notice: null, problem: "power status could not be read; refusing to build" };
  }
  if (power.onAc) return { ok: true, notice: null, problem: null };
  const pct = power.batteryPercent;
  if (typeof pct !== "number" || !Number.isFinite(pct) || pct < 0 || pct > 100) {
    return { ok: false, notice: null, problem: "computer is on battery power and battery percentage could not be read; connect AC charger" };
  }
  if (pct < minBatteryPercent) {
    return { ok: false, notice: null, problem: `computer is on battery power at ${pct}% (minimum ${minBatteryPercent}%); connect AC charger` };
  }
  return { ok: true, notice: `Power: on battery at ${pct}% (>= ${minBatteryPercent}%), continuing.`, problem: null };
}

/** Detects whether the host computer is on AC power and reads battery percentage when on battery. */
export function defaultPowerStatus(platform = process.platform, exec = execFileSync) {
  if (platform === "darwin") {
    const out = exec("pmset", ["-g", "batt"], { encoding: "utf8", stdio: ["ignore", "pipe", "pipe"] });
    const pctMatch = /(\d{1,3})%/.exec(out);
    const batteryPercent = pctMatch ? Number(pctMatch[1]) : null;
    if (/AC Power/i.test(out)) return { onAc: true, batteryPercent };
    if (/Battery Power/i.test(out)) return { onAc: false, batteryPercent };
    return { onAc: false, batteryPercent: null };
  }
  if (platform === "win32") {
    const out = exec(
      "powershell",
      [
        "-NoProfile",
        "-Command",
        "Add-Type -AssemblyName System.Windows.Forms; $p = [System.Windows.Forms.SystemInformation]::PowerStatus; \"$($p.PowerLineStatus)|$([math]::Floor($p.BatteryLifePercent * 100))\"",
      ],
      { encoding: "utf8", stdio: ["ignore", "pipe", "pipe"] },
    ).trim();
    const [status = "", pctRaw = ""] = out.split("|");
    const pct = /^\d{1,3}$/.test(pctRaw) && Number(pctRaw) <= 100 ? Number(pctRaw) : null;
    return { onAc: /^Online$/i.test(status), batteryPercent: pct };
  }
  return { onAc: true, batteryPercent: null };
}

/** Reads free bytes on the filesystem containing `targetPath`. */
export function defaultFreeDiskBytes(targetPath = process.cwd()) {
  const s = statfsSync(targetPath);
  return Number(s.bavail) * Number(s.bsize);
}

/** True when the app config builds with Gradle (explicit `gradle` block or a gradlew compile step). */
export function isGradleApp(config) {
  if (!config || typeof config !== "object") return false;
  if (config.gradle !== undefined) return true;
  return appsOf(config).some((app) =>
    (app?.steps?.compile ?? []).some((s) => Array.isArray(s?.run) && /(?:^|[/\\])gradlew(?:\.bat)?$/i.test(s.run[0] ?? "")),
  );
}

/**
 * Checks Mac Gradle build prerequisites before compiling: working ANDROID_HOME and a non-Homebrew
 * Java 17 JAVA_HOME. Returns one-line errors naming the expected path; never guesses silently.
 */
export function checkMacGradleToolchain({
  env = process.env,
  isMac = process.platform === "darwin",
  home = homedir(),
  exists = existsSync,
  exec = null,
} = {}) {
  if (!isMac) return [];
  const problems = [];
  const expectedAndroid = posix.join(home, "Library", "Android", "sdk");
  const expectedJava = posix.join(home, "ks-build-tools", "temurin-17.jdk", "Contents", "Home");

  const androidHome = String(env.ANDROID_HOME ?? "").trim();
  if (!androidHome) {
    problems.push(`ANDROID_HOME is not set; expected a working Android SDK at ${expectedAndroid}`);
  } else if (!exists(androidHome) || (!exists(posix.join(androidHome, "platforms")) && !exists(posix.join(androidHome, "platform-tools")))) {
    problems.push(`ANDROID_HOME (${androidHome}) is not a valid Android SDK; expected ${expectedAndroid}`);
  }

  const javaHome = String(env.JAVA_HOME ?? "").trim();
  if (!javaHome) {
    problems.push(`JAVA_HOME is not set; expected Java 17 (not Homebrew) at ${expectedJava}`);
  } else if (/\/(?:opt\/homebrew|usr\/local\/(?:opt|Cellar))(?:\/|$)|homebrew/i.test(javaHome)) {
    problems.push(`JAVA_HOME (${javaHome}) points to Homebrew Java; expected Java 17 at ${expectedJava}`);
  } else {
    const javaBin = posix.join(javaHome, "bin", "java");
    if (!exists(javaBin)) {
      problems.push(`JAVA_HOME (${javaHome}) has no bin/java; expected Java 17 at ${expectedJava}`);
    } else {
      try {
        let out = "";
        if (exec) {
          out = String(exec(javaBin, ["-version"], { encoding: "utf8", stdio: ["ignore", "pipe", "pipe"] }) ?? "");
        } else {
          const r = spawnSync(javaBin, ["-version"], { encoding: "utf8", stdio: ["ignore", "pipe", "pipe"] });
          if (r.error) throw r.error;
          if (r.status !== 0) throw new Error((r.stderr || r.stdout || `exit ${r.status}`).trim());
          out = `${r.stdout ?? ""}\n${r.stderr ?? ""}`;
        }
        const m = /\bversion\s+"(\d+)(?:\.\d+)*/i.exec(out);
        const major = m ? Number(m[1]) : NaN;
        if (major !== 17) {
          const label = Number.isFinite(major) ? `Java ${major}` : "an unrecognized Java version";
          problems.push(`JAVA_HOME (${javaHome}) is ${label}, not Java 17; expected ${expectedJava}`);
        }
      } catch (e) {
        const msg = String(e?.message || e).split("\n")[0];
        problems.push(`JAVA_HOME (${javaHome}) failed to run bin/java -version (${msg}); expected Java 17 at ${expectedJava}`);
      }
    }
  }
  return problems;
}

/**
 * Refuses dirty tree, unpushed commit, missing Mac Gradle toolchain (for Gradle apps on Mac),
 * battery below 50% (or unreadable battery percentage), or < 20 GB free.
 */
export function runPreflight({
  repoDir = process.cwd(),
  commit = "HEAD",
  config = null,
  platforms = null,
  env = process.env,
  isMac = process.platform === "darwin",
  home = homedir(),
  exists = existsSync,
  minFreeBytes = MIN_FREE_DISK_BYTES,
  isDirty = null,
  isPushed = null,
  powerStatus = null,
  isOnAcPower = null,
  freeDiskBytes = null,
  exec = execFileSync,
} = {}) {
  const problems = [];
  const notices = [];

  const dirty = isDirty !== null
    ? isDirty
    : exec("git", ["-C", repoDir, "status", "--porcelain"], { encoding: "utf8", stdio: ["ignore", "pipe", "pipe"] }).trim().length > 0;
  if (dirty) problems.push("working tree is dirty; commit or clean changes before building a release");

  let resolvedCommit = commit;
  if (isPushed !== null) {
    if (!isPushed) problems.push(`commit ${commit} is not pushed to origin`);
  } else {
    resolvedCommit = exec("git", ["-C", repoDir, "rev-parse", commit], { encoding: "utf8", stdio: ["ignore", "pipe", "pipe"] }).trim();
    const remotes = exec("git", ["-C", repoDir, "branch", "-r", "--contains", resolvedCommit], {
      encoding: "utf8",
      stdio: ["ignore", "pipe", "pipe"],
    }).trim();
    const tags = exec("git", ["-C", repoDir, "tag", "--points-at", resolvedCommit], {
      encoding: "utf8",
      stdio: ["ignore", "pipe", "pipe"],
    }).trim();
    if (!remotes && !tags) {
      problems.push(`commit ${resolvedCommit} is not pushed to any remote branch`);
    }
  }

  if (config && isGradleApp(config) && (!platforms || platforms.includes("mac"))) {
    const javaExec = exec === execFileSync ? null : exec;
    problems.push(...checkMacGradleToolchain({ env, isMac, home, exists, exec: javaExec }));
  }

  const power = powerStatus !== null
    ? powerStatus
    : isOnAcPower !== null
      ? { onAc: Boolean(isOnAcPower), batteryPercent: null }
      : defaultPowerStatus();
  const powerRes = checkPowerStatus(power);
  if (powerRes.notice) {
    notices.push(powerRes.notice);
    console.log(powerRes.notice);
  }
  if (!powerRes.ok) problems.push(powerRes.problem);

  const freeBytes = freeDiskBytes !== null ? freeDiskBytes : defaultFreeDiskBytes(repoDir);
  if (!(freeBytes >= minFreeBytes)) {
    const freeGb = (freeBytes / (1024 ** 3)).toFixed(2);
    const minGb = (minFreeBytes / (1024 ** 3)).toFixed(0);
    problems.push(`insufficient free disk space: ${freeGb} GB free (minimum ${minGb} GB)`);
  }

  return { ok: problems.length === 0, commit: resolvedCommit, freeBytes, notices, problems };
}

/** Exports git submodules pinned at `commit` (recursively) from their local checkouts. */
function extractSubmodules(repoDir, commit, destDir, exec = execFileSync) {
  const tree = String(exec("git", ["-C", repoDir, "ls-tree", "-r", commit], { encoding: "utf8", stdio: ["ignore", "pipe", "pipe"] }));
  const submoduleLineRe = new RegExp(`^160000\\s+commit\\s+(${GIT_OID_HEX_SRC})\\t(.+)$`);
  for (const line of tree.split(/\r?\n/)) {
    const m = submoduleLineRe.exec(line);
    if (!m) continue;
    const [, subSha, subPath] = m;
    if (!isPlainPath(subPath)) throw new Error(`unsafe submodule path: ${subPath}`);
    const subDir = join(repoDir, subPath);
    if (!existsSync(join(subDir, ".git"))) {
      throw new Error(`submodule ${subPath} is not checked out (expected commit ${subSha.slice(0, 12)})`);
    }
    const subDest = join(destDir, subPath);
    mkdirSync(subDest, { recursive: true });
    const tarPath = join(destDir, "..", ".ks-submodule-archive.tar");
    try {
      exec("git", ["-C", subDir, "archive", "--format=tar", "-o", tarPath, subSha], { stdio: ["ignore", "pipe", "pipe"] });
      exec("tar", ["-xf", tarPath, "-C", subDest], { stdio: ["ignore", "pipe", "pipe"] });
    } finally {
      if (existsSync(tarPath)) unlinkSync(tarPath);
    }
    extractSubmodules(subDir, subSha, subDest, exec);
  }
}

/** Extracts a clean commit copy via `git archive` (never builds from a dirty worktree). */
export function extractCleanArchive(repoDir, commit, destDir, exec = execFileSync, { submodules = false } = {}) {
  mkdirSync(destDir, { recursive: true });
  const tarPath = join(destDir, "..", ".ks-archive.tar");
  try {
    exec("git", ["-C", repoDir, "archive", "--format=tar", "-o", tarPath, commit], { stdio: ["ignore", "pipe", "pipe"] });
    exec("tar", ["-xf", tarPath, "-C", destDir], { stdio: ["ignore", "pipe", "pipe"] });
  } finally {
    if (existsSync(tarPath)) unlinkSync(tarPath);
  }
  if (submodules) extractSubmodules(repoDir, commit, destDir, exec);
}

/** Refuses any directory that already exists and contains files. */
export function assertEmptyOrNewDir(dirPath) {
  if (!existsSync(dirPath)) return;
  const entries = readdirSync(dirPath);
  if (entries.length > 0) {
    throw new Error(`refusing to use non-empty output directory ${dirPath} (found ${entries.length} item(s): ${entries.slice(0, 5).join(", ")})`);
  }
}

/** Runs PowerShell on the Windows PC. */
const remotePowershell = (host, script, options = { stdio: "inherit" }, exec = execFileSync) => exec("ssh", [host, `powershell -NoProfile -Command "${script}"`], options);

/** Runs windows-build-setup.ps1 there: tools, power, free disk. It changes nothing. */
export function runRemoteWindowsPreflight(host, exec = execFileSync) {
  const script = `${REMOTE_BUILD_ROOT}/preflight-${Date.now()}.ps1`;
  remotePowershell(host, `New-Item -ItemType Directory -Force -Path '${REMOTE_BUILD_ROOT}' | Out-Null`, undefined, exec);
  try {
    exec("scp", [join(dirname(TOOL), "windows-build-setup.ps1"), `${host}:${script}`], { stdio: "inherit" });
    exec("ssh", [host, `powershell -NoProfile -ExecutionPolicy Bypass -File "${script}" -MinFreeGB 20`], { stdio: "inherit" });
  } finally {
    try { remotePowershell(host, `Remove-Item -LiteralPath '${script}' -Force -ErrorAction SilentlyContinue`, { stdio: "ignore" }, exec); } catch { /* one small script stays */ }
  }
}

// ----- one build, on the computer it runs on (the Mac, or the Windows PC) -----

/** Runs an app's own command. On Windows through Git Bash, which finds npm.cmd and sh as the apps' CI does. */
export function runStep(platform, argv, options) {
  if (platform !== "windows" || process.platform !== "win32") return execFileSync(argv[0], argv.slice(1), { stdio: "inherit", ...options });
  return execFileSync(process.env.KS_GIT_BASH || GIT_BASH_WIN, ["-c", '"$@"', "_", ...argv], { stdio: "inherit", ...options });
}

/** The same without waiting: for programs that are compiled beside the app. */
export function startStep(platform, argv, options) {
  const bash = platform === "windows" && process.platform === "win32";
  return new Promise((done, fail) => {
    const child = spawn(bash ? process.env.KS_GIT_BASH || GIT_BASH_WIN : argv[0], bash ? ["-c", '"$@"', "_", ...argv] : argv.slice(1), { stdio: "inherit", ...options });
    child.on("error", fail);
    child.on("close", (code) => (code === 0 ? done() : fail(new Error(`Command failed: ${argv.join(" ")}`))));
  });
}

/** With forward slashes, which Git Bash, cargo and Node all take on Windows. */
const slashes = (path) => (process.platform === "win32" ? path.replaceAll("\\", "/") : path);

/** Refuses the owner's development `~/.gradle` directory. */
export function assertDedicatedReleaseGradleHome(gradleHome) {
  if (!gradleHome) throw new Error("release GRADLE_USER_HOME is required");
  const normalized = String(gradleHome).replaceAll("\\", "/").replace(/\/+$/, "");
  const homeNorm = homedir().replaceAll("\\", "/").replace(/\/+$/, "");
  if (normalized === `${homeNorm}/.gradle` || /\/\.gradle$/i.test(normalized)) {
    throw new Error(`refusing to use development Gradle folder "${gradleHome}"; use a dedicated release-only folder`);
  }
  return gradleHome;
}

/** The environment of a clean build (D45): its own target folder and Cargo home, and no shared caches. */
export const buildEnv = (targetDir, cargoHome) => ({ CARGO_TARGET_DIR: targetDir, CARGO_HOME: assertDedicatedReleaseCargoHome(cargoHome), RUSTC_WRAPPER: "", SCCACHE_DIR: "", STREAMFLIX_FFMPEG_CACHE: "" });

/** The name of the folder with kept compiled code: another one for anything that changes the result. */
export function targetCacheName(config, src, platform, variant, rustcVersion) {
  const text = (path) => (path && existsSync(join(src, path)) ? readFileSync(join(src, path), "utf8") : "");
  const buildSteps = isMultiApp(config)
    ? appsOnPlatform(config, platform).map((a) => ({ app: a.app, compile: stepsOf(a, "compile", { platform, variant }) }))
    : stepsOf(config, "compile", { platform, variant });
  return computeTargetCacheKey({
    cargoLock: text(config.cargo.lock),
    cargoToml: text(config.cargo.manifest),
    cargoConfig: text(config.cargo.config),
    rustcVersion,
    build: JSON.stringify(buildSteps),
    variant,
  });
}

/**
 * Builds one package from the clean source in <root>/src and leaves it in <root>/out, with sums.txt
 * and result.json beside it. `job`: { config, platform, variant, version, repo, cargoHome,
 * targetCacheRoot, warm, previous, keychain, refApp }.
 */
export async function buildHere(root, job, { run = runStep, start = startStep, exec = execFileSync, sign = withSigningKeychain, passwordBuffer = null } = {}) {
  const { config, platform, variant, version, warm = false } = job;
  const src = join(root, "src"), out = join(root, "out");
  const steps = {}, result = { targetCache: { enabled: false, hit: false, key: null }, ffmpegCache: { enabled: false, hit: false, key: null }, steps, sizes: {}, programs: {} };
  const since = (from) => Math.round((Date.now() - from) / 100) / 10;
  const began = Date.now();
  const begin = (name) => {
    const from = Date.now();
    console.log(`[${platform}] START ${name}`);
    return (error) => {
      if (error) result.stop ??= { step: name, reason: String(error.message || error).split("\n")[0].slice(0, 200) };
      steps[name] = since(from);
      console.log(`[${platform}] ${error ? "STOPPED" : "DONE"} ${name} (${steps[name]}s)`);
    };
  };
  const step = (name, fn) => {
    const end = begin(name);
    let value;
    try { value = fn(); } catch (e) { end(e); throw e; }
    end();
    return value;
  };
  const save = () => writeFileSync(join(root, "result.json"), `${JSON.stringify(result, null, 2)}\n`);
  let link = null;
  try {
    mkdirSync(out, { recursive: true });
    const lock = () => readFileSync(join(src, config.cargo.lock), "utf8");
    // Unpacked sources are made again from the checked downloads.
    if (platform === "windows") forgetCheckedLock(job.cargoHome);
    for (const folder of ["registry/src", "git/checkouts"]) rmSync(join(job.cargoHome, folder), { recursive: true, force: true, maxRetries: 5, retryDelay: 250 });
    step("check-downloads", () => {
      const check = verifyCargoCrateCache(job.cargoHome, lock(), { pruneStale: true });
      if (!check.ok) throw new Error(`the crates do not match Cargo.lock: ${check.problems.join("; ")}`);
      if (platform === "windows") rememberCheckedLock(job.cargoHome, lock());
    });

    let target = join(root, "cargo-target");
    if (job.targetCacheRoot) {
      const name = targetCacheName(config, src, platform, variant, exec("rustc", ["-vV"], { encoding: "utf8" }));
      target = join(job.targetCacheRoot, name);
      result.targetCache = { enabled: true, hit: existsSync(join(target, TARGET_CACHE_MARKER)), key: name };
      console.log(`[${platform}] kept third-party code: ${result.targetCache.hit ? "found" : "none yet"} (${name})`);
      writeTargetCacheMarker(target, { key: name, variant });
    }
    mkdirSync(target, { recursive: true });
    const gradleEnv = job.gradleHome ? { GRADLE_USER_HOME: slashes(assertDedicatedReleaseGradleHome(job.gradleHome)) } : {};
    if (job.gradleHome) mkdirSync(job.gradleHome, { recursive: true });
    let ffmpegEntry = null;
    if ((platform === "windows" || platform === "mac") && variant === "prod" && job.ffmpegCacheRoot && job.ffmpegInputs) {
      ffmpegEntry = prepareReleaseFfmpegCache({ cacheRoot: job.ffmpegCacheRoot, inputs: { ...job.ffmpegInputs, platform: job.ffmpegInputs.platform ?? platform }, env: process.env });
      result.ffmpegCache = { enabled: true, hit: ffmpegEntry.hit, key: ffmpegEntry.key, ...(ffmpegEntry.reason ? { reason: ffmpegEntry.reason } : {}) };
      console.log(`[${platform}] release FFmpeg cache: ${ffmpegEntry.hit ? "verified hit" : `miss (${ffmpegEntry.reason})`} (${ffmpegEntry.key})`);
    }
    const ffmpegEnv = ffmpegEntry?.hit ? { KS_RELEASE_FFMPEG_CACHE_DIR: slashes(ffmpegEntry.dir) } : {};
    const env = { ...process.env, ...buildEnv(slashes(target), slashes(job.cargoHome)), ...gradleEnv, ...ffmpegEnv };
    const targets = appsOnPlatform(config, platform);
    const verifyApps = desktopAppsForVerify(config);
    const verifyAppsArgs = verifyApps ? ["--apps", JSON.stringify(verifyApps)] : [];
    const valuesFor = (app) => {
      const file = fileName(app, platform, variant, version);
      const vals = { version, variant, target: slashes(target), out: slashes(out), file: slashes(join(out, file)) };
      if (platform === "mac") {
        const rawBundle = app.mac.bundle[variant];
        vals.bundle = rawBundle.includes("{target}") ? rawBundle.replaceAll("{target}", target) : join(src, rawBundle);
      }
      return { file, vals };
    };
    const runAppSteps = (app, section, prefix, values, more = {}) => stepsOf(app, section, { platform, variant, warm }, { ...values, ...more })
      .forEach((s, i) => step(`${prefix}${section}-${i + 1}`, () => run(platform, s.run, { cwd: join(src, s.in), env })));

    // Run prepare (deduped across apps in multi-app mode).
    const seenPrep = new Set();
    targets.forEach((app) => {
      const prefix = isMultiApp(config) ? `${app.app}:` : "";
      stepsOf(app, "prepare", { platform, variant, warm }, valuesFor(app).vals).forEach((s, i) => {
        const key = `${s.in}\0${JSON.stringify(s.run)}`;
        if (isMultiApp(config) && seenPrep.has(key)) return;
        seenPrep.add(key);
        step(`${prefix}prepare-${i + 1}`, () => run(platform, s.run, { cwd: join(src, s.in), env }));
      });
    });

    // Our own code is compiled anew every time, and no package of an earlier version may stay (D112);
    // also after a build that stopped half-way. Skipped when cargo.cleanOwn is false.
    const besideTarget = join(target, "beside");
    const allPrograms = targets.flatMap((app) => stepsOf(app, "compile", { platform, variant, warm }).flatMap((s) => s.beside ?? []));
    const skipCleanOwn = config.cargo.cleanOwn === false;
    const crates = skipCleanOwn ? [] : ownCrates(lock());
    for (const [name, folder] of [["clean-own-code", target], ["clean-own-code-beside", besideTarget]]) if (!skipCleanOwn && existsSync(join(folder, "release"))) step(name, () => {
      for (const old of ["bundle", ...allPrograms]) rmSync(join(folder, "release", old), { recursive: true, force: true });
      if (crates.length) run(platform, ["cargo", "clean", "--release", "--manifest-path", config.cargo.manifest, ...crates.flatMap((c) => ["-p", c])], { cwd: src, env: { ...env, CARGO_TARGET_DIR: slashes(folder) } });
    });

    // Compile all apps on this platform before unlocking the keychain once for macOS signing.
    const built = [];
    for (const app of targets) {
      const prefix = isMultiApp(config) ? `${app.app}:` : "";
      const { file, vals } = valuesFor(app);
      const compile = stepsOf(app, "compile", { platform, variant, warm }, vals);
      const programs = compile.flatMap((s) => s.beside ?? []);
      if (!programs.length) runAppSteps(app, "compile", prefix, vals);
      else {
        const inside = stepsOf(app, "compile", { platform, variant, warm }, { ...vals, target: slashes(besideTarget) });
        const half = async (beside) => {
          for (const [i, s] of (beside ? inside : compile).entries()) {
            if (Boolean(s.beside) !== beside) continue;
            const end = begin(`${prefix}compile-${i + 1}`);
            try { await start(platform, beside ? ["nice", "-n", "19", ...s.run] : s.run, { cwd: join(src, s.in), env: beside ? { ...env, CARGO_TARGET_DIR: slashes(besideTarget) } : env }); } catch (e) { end(e); throw e; }
            end();
          }
        };
        const failed = (await Promise.allSettled([half(false), half(true)])).find((r) => r.status === "rejected");
        if (failed) throw failed.reason;
        step(`${prefix}collect-programs`, () => { for (const f of programs) copyFileSync(join(besideTarget, "release", f), join(target, "release", f)); });
      }
      built.push({ app, prefix, file, vals });
    }
    if (result.targetCache.enabled) step("prune-kept-code", () => pruneTargetCacheDirs(job.targetCacheRoot, variant, { keep: TARGET_CACHE_KEEP, activeName: result.targetCache.key }));
    if (ffmpegEntry && !ffmpegEntry.hit && job.ffmpegOutputDir && existsSync(job.ffmpegOutputDir)) {
      step("save-release-ffmpeg-cache", () => {
        populateFfmpegCacheDir(job.ffmpegOutputDir, ffmpegEntry.dir);
        pruneFfmpegCacheDirs(job.ffmpegCacheRoot, { keep: FFMPEG_CACHE_KEEP, activeName: ffmpegEntry.key });
      });
    }
    for (const f of existsSync(join(target, "release")) ? readdirSync(join(target, "release"), { withFileTypes: true }) : []) {
      const entryFile = join(target, "release", f.name);
      if (f.isFile() && (platform === "windows" ? /\.exe$/i.test(f.name) : !f.name.includes(".") && statSync(entryFile).mode & 0o111)) result.programs[f.name] = statSync(entryFile).size;
    }
    if (warm) return result;

    // The apps' packaging scripts read <target>/release in the repository.
    if (config.target) {
      link = join(src, config.target, "release");
      mkdirSync(dirname(link), { recursive: true });
      if (lstatSync(link, { throwIfNoEntry: false })) throw new Error(`${config.target}/release is in the repository`);
      symlinkSync(join(target, "release"), link, process.platform === "win32" ? "junction" : "dir");
    }
    if (platform === "mac") {
      for (const { app, prefix, vals } of built) runAppSteps(app, "mac.bundle", prefix, vals);
      if (variant === "prod") {
        step("mac.sign", () => {
          try {
            return sign(job.keychain, (keychain) => {
              const identity = resolveKeychainSigningIdentity(keychain, { requireTrusted: true, exec });
              for (const { app, prefix, vals } of built) {
                const refApp = !isMultiApp(config) ? job.refApp : app.mac?.installed;
                const match = verifyInstalledAppCert({ keychainCertSha256: identity.sha256, keychainSha1: identity.sha1, refApp, version, firstSigned: app.mac?.firstSigned, exec });
                if (!match.ok) throw new Error(`${isMultiApp(config) ? `${app.name}: ` : ""}${match.problem}`);
                runAppSteps(app, "mac.sign", prefix, vals, { identity: identity.sha1 });
              }
            }, passwordBuffer ? { passwordBuffer } : undefined);
          } finally {
            if (passwordBuffer) passwordBuffer.fill(0);
          }
        });
      } else {
        for (const { app, prefix, vals } of built) runAppSteps(app, "mac.sign", prefix, vals, { identity: "-" });
      }
      for (const { prefix, vals } of built) {
        step(`${prefix}check-app`, () => {
          const got = exec("/usr/libexec/PlistBuddy", ["-c", "Print :CFBundleShortVersionString", join(vals.bundle, "Contents/Info.plist")], { encoding: "utf8" }).trim();
          if (got !== version) throw new Error(`the app says version ${got}, not ${version}`);
          exec("codesign", ["--verify", "--deep", "--strict", vals.bundle], { stdio: "inherit" });
        });
      }
    }
    for (const { app, prefix, file, vals } of built) {
      runAppSteps(app, `${platform}.package`, prefix, vals);
      if (!existsSync(join(out, file))) throw new Error(`the steps made no ${file}`);
      step(`${prefix}check-identity`, () => {
        const dir = join(root, "verify");
        mkdirSync(join(dir, "files"), { recursive: true });
        copyFileSync(join(out, file), join(dir, "files", file));
        const previous = job.previous ? ["--previous", join(root, "previous")] : [];
        const renamed = !isMultiApp(config) && config.renamedFrom ? ["--renamed-from", config.renamedFrom] : [];
        exec(process.execPath, [VERIFY, "identity", "--dir", dir, ...previous, "--repo", job.repo, "--tag", `v${version}`, "--version", version, "--only", VERIFY_KIND[platform], ...verifyAppsArgs, ...renamed, ...(variant === "dev" ? ["--report"] : [])], { stdio: "inherit" });
        rmSync(dir, { recursive: true, force: true });
      });
    }
    const { sumsText } = writeChecksums(out, join(root, "sums"));
    writeFileSync(join(root, "sums.txt"), sumsText);
    for (const name of parseSums(sumsText).keys()) result.sizes[name] = statSync(join(out, name)).size;
    return result;
  } finally {
    if (passwordBuffer) passwordBuffer.fill(0);
    // The link goes before anything removes the folder around it: what is behind it stays.
    if (link) unlinkLink(link);
    result.seconds = since(began);
    save();
  }
}

// ----- the Windows PC, from the Mac -----

/** Starts the build there; the tool itself came along, so both computers run the same version. */
export const remoteScript = (remoteBase) => {
  if (!isSafeRemoteBuildDir(remoteBase)) throw new Error(`unsafe remote build directory: ${remoteBase}`);
  return [
    "#!/usr/bin/env bash",
    "set -euo pipefail",
    `cd "$(cygpath -u '${remoteBase}')"`,
    'export PATH="$HOME/.cargo/bin:$PATH"',
    "if [ -z \"${WIX:-}\" ]; then export WIX='C:\\Program Files (x86)\\WiX Toolset v3.14\\'; fi",
    "tar -xf bundle.tar",
    "exec node tools/typescript/tools/release-build.mjs worker --root .",
    "",
  ].join("\n");
};

/** Every fetched file is one the PC recorded, and the same bytes. */
export function fetchedProblems(dir, sumsText) {
  const sums = parseSums(sumsText);
  if (!sums.size) return ["the Windows PC recorded no files"];
  const names = readdirSync(dir);
  return [
    ...names.filter((n) => !sums.has(n)).map((n) => `${n} is not in the list of the Windows PC`),
    ...[...sums].flatMap(([n, want]) => (!names.includes(n) ? [`${n} did not arrive`] : sha256File(join(dir, n)) !== want ? [`${n} changed on the way`] : [])),
  ];
}

/** Goes into a command for the PC, so nothing but a plain path. */
function plainFolder(path) {
  if (!/^C:\/[\w./-]+$/.test(path) || path.includes("..")) throw new Error(`not a plain folder on C: ${path}`);
  return path;
}

/**
 * Whether the PC's release Cargo home holds the checked crates of this Cargo.lock. Any doubt means
 * no, and they are uploaded. The PC checks every crate before the build in both cases.
 */
export function remoteHasCrates(host, cargoHome, lockText, exec = execFileSync) {
  plainFolder(cargoHome);
  try {
    return String(remotePowershell(host, `Get-Content -Raw -LiteralPath '${cargoHome}/${CHECKED_LOCK_MARKER}' -ErrorAction SilentlyContinue`, { encoding: "utf8", stdio: ["ignore", "pipe", "pipe"] }, exec)).trim() === lockHash(lockText);
  } catch { return false; }
}

/**
 * Removes a build folder there. Not with PowerShell: its version 5 follows a junction and empties the
 * folder behind it. The PC's node gets remove-build-folder.mjs on its standard input and checks the
 * folder's name once more.
 */
export function removeOnWindows(host, dir, exec = execFileSync) {
  if (!isSafeRemoteBuildDir(dir)) throw new Error(`not a build folder: ${dir}`);
  const script = `${readFileSync(join(dirname(TOOL), "remove-build-folder.mjs"), "utf8")}\nremoveBuildFolder(process.argv[2]);\n`;
  exec("ssh", [host, `node --input-type=module - ${dir}`], { input: script, stdio: ["pipe", "inherit", "inherit"] });
}

/** Builds on the Windows PC and brings the checked files to `root`/out. */
export function buildOnWindows(root, job, exec = execFileSync) {
  const { host, commit, winCargoHome, winGradleHome, winTargetCacheRoot } = job;
  assertDedicatedReleaseCargoHome(winCargoHome);
  if (winGradleHome) assertDedicatedReleaseGradleHome(winGradleHome);
  for (const path of [winCargoHome, winGradleHome, winTargetCacheRoot].filter(Boolean)) plainFolder(path);
  const remoteBase = `${REMOTE_BUILD_ROOT}/${cacheIdOf(job.config)}-${job.variant}-${job.version}-${commit.slice(0, 12)}-${Date.now()}`;
  const script = remoteScript(remoteBase);
  const stage = join(root, "stage"), inherit = { stdio: "inherit" };
  mkdirSync(stage, { recursive: true });
  writeFileSync(join(stage, "job.json"), JSON.stringify({ ...job, cargoHome: winCargoHome, gradleHome: winGradleHome || null, targetCacheRoot: winTargetCacheRoot || null }));
  exec("tar", ["-cf", join(root, "bundle.tar"), "-C", stage, "."], { env: { ...process.env, COPYFILE_DISABLE: "1" }, ...inherit });
  writeFileSync(join(root, "build.sh"), script);
  // The time around the build, which the PC does not see.
  const times = {};
  const timed = (name, fn) => { const from = Date.now(); try { return fn(); } finally { times[name] = Math.round((Date.now() - from) / 100) / 10; } };
  const made = [remoteBase, winCargoHome, winGradleHome, winTargetCacheRoot].filter(Boolean).map((p) => `'${p}'`).join(",");
  try {
    remotePowershell(host, `New-Item -ItemType Directory -Force -Path ${made} | Out-Null`, inherit, exec);
    timed("upload", () => { for (const f of ["bundle.tar", "build.sh"]) exec("scp", [join(root, f), `${host}:${remoteBase}/${f}`], inherit); });
    let failed = null;
    try { timed("remote", () => exec("ssh", [host, `"${GIT_BASH_WIN}" -l "${remoteBase}/build.sh"`], inherit)); } catch (e) { failed = e; }
    // The times and the reason of a stop come along also from a failed build.
    try { exec("scp", [`${host}:${remoteBase}/result.json`, join(root, "result.json")], inherit); } catch { /* it stopped before the first step */ }
    if (failed) throw new Error("the build on the Windows PC failed");
    if (job.warm) return;
    const fetched = join(root, "fetched");
    mkdirSync(fetched, { recursive: true });
    timed("fetch", () => {
      exec("scp", [`${host}:${remoteBase}/sums.txt`, join(root, "sums.txt")], inherit);
      exec("scp", [`${host}:${remoteBase}/out/*`, `${fetched}/`], inherit);
    });
    const problems = fetchedProblems(fetched, readFileSync(join(root, "sums.txt"), "utf8"));
    if (problems.length) throw new Error(problems.join("; "));
    renameSync(fetched, join(root, "out"));
  } finally {
    const file = join(root, "result.json");
    try { writeFileSync(file, JSON.stringify({ ...(existsSync(file) ? JSON.parse(readFileSync(file, "utf8")) : {}), transfer: times })); } catch { /* the times are not worth a build */ }
    try {
      removeOnWindows(host, remoteBase, exec);
    } catch (e) {
      console.error(`WARNING: ${remoteBase} may still be on the Windows PC (${e.message.split("\n")[0]}). Remove it by hand, the link src/${job.config.target ?? "target"}/release first: behind it is the kept code.`);
    }
    rmSync(stage, { recursive: true, force: true });
    rmSync(join(root, "bundle.tar"), { force: true });
  }
}

// ----- both together -----

/** Downloads the crates for every wanted platform once, checks them, and returns what a PC needs of them. */
function fetchCrates({ config, src, platforms, cargoHome }) {
  mkdirSync(assertDedicatedReleaseCargoHome(cargoHome), { recursive: true });
  const env = { ...process.env, ...buildEnv(join(src, ".unused"), cargoHome) };
  for (const p of platforms) execFileSync("cargo", ["fetch", "--locked", "--manifest-path", config.cargo.manifest, "--target", p === "mac" ? "aarch64-apple-darwin" : "x86_64-pc-windows-msvc"], { cwd: src, env, stdio: "inherit" });
  const check = verifyCargoCrateCache(cargoHome, readFileSync(join(src, config.cargo.lock), "utf8"), { pruneStale: true });
  if (!check.ok) throw new Error(`the crates do not match Cargo.lock: ${check.problems.join("; ")}`);
  console.log(`${check.verifiedCount} crate(s) match Cargo.lock.`);
}

/** The previous release's package(s), for the identity check. True when there is one. */
function fetchPrevious({ config, platform, version, repo, root }) {
  const stand = mkdtempSync(join(tmpdir(), "ks-previous-"));
  try {
    mkdirSync(join(stand, "files"));
    for (const app of appsOnPlatform(config, platform)) {
      writeFileSync(join(stand, "files", fileName(app, platform, "prod", version)), "");
    }
    const verifyApps = desktopAppsForVerify(config);
    const appsArgs = verifyApps ? ["--apps", JSON.stringify(verifyApps)] : [];
    execFileSync(process.execPath, [VERIFY, "previous", "--dir", stand, "--previous", join(root, "previous"), "--repo", repo, "--tag", `v${version}`, "--version", version, "--only", VERIFY_KIND[platform], ...appsArgs], { stdio: "inherit" });
    return existsSync(join(root, "previous"));
  } finally {
    rmSync(stand, { recursive: true, force: true });
  }
}

/** Reads an ephemeral secret buffer from stdin (zeroes intermediate chunks). */
async function readStdinBuffer() {
  const chunks = [];
  for await (const chunk of process.stdin) {
    chunks.push(Buffer.isBuffer(chunk) ? chunk : Buffer.from(chunk));
  }
  const combined = Buffer.concat(chunks);
  for (const c of chunks) c.fill(0);
  return combined;
}

/** One of the two halves as a program of its own; what it prints goes to `log`, or straight on. */
function startHalf(command, root, log, stdinBuffer = null) {
  return new Promise((done) => {
    const stdinMode = stdinBuffer ? "pipe" : "ignore";
    const stdio = log ? [stdinMode, "pipe", "pipe"] : [stdinMode, "inherit", "inherit"];
    const child = spawn(process.execPath, [TOOL, command, "--root", root], { stdio });
    if (stdinBuffer && child.stdin) {
      child.stdin.on("error", () => {});
      child.stdin.end(stdinBuffer);
    }
    if (log) {
      const file = createWriteStream(log);
      child.stdout.pipe(file, { end: false });
      child.stderr.pipe(file, { end: false });
      child.on("close", () => file.end());
    }
    child.on("error", (e) => { console.error(e.message); done(1); });
    child.on("close", (code) => done(code ?? 1));
  });
}

/** One line for the records, without a path or a user name. */
export function formatReleaseMetrics({ app, version, variant, commit, results, totalSeconds }) {
  return JSON.stringify({
    schema: 2, app, version, variant, commit: normalizeHex(commit).slice(0, 12),
    platforms: Object.fromEntries(Object.entries(results).map(([p, r]) => [p, { targetCache: r.targetCache ?? null, steps: r.steps ?? {}, ...(r.transfer ? { transfer: r.transfer } : {}), sizes: r.sizes ?? {}, programs: r.programs ?? {}, seconds: r.seconds ?? null, stop: r.stop ? r.stop.step : null }])),
    totalSeconds: Number(totalSeconds),
  });
}

/** Builds one variant on every wanted computer at the same time. */
async function buildVariant(o, variant, work) {
  const { config, version, commit, platforms, repo } = o;
  const start = Date.now(), halves = [];
  for (const platform of platforms) {
    const root = join(work, platform);
    mkdirSync(root, { recursive: true });
    const job = { config, platform, variant, version, commit, repo, warm: o.warm, previous: variant === "prod" && !o.warm && fetchPrevious({ config, platform, version, repo, root }) };
    if (platform === "mac") {
      cpSync(o.src, join(root, "src"), { recursive: true, verbatimSymlinks: true });
      const sendPw = variant === "prod" && Boolean(o.keychainPasswordBuf && o.keychainPasswordBuf.length > 0);
      Object.assign(job, { cargoHome: o.cargoHome, gradleHome: o.gradleHome || null, keychain: o.keychain, refApp: o.refApp, ...(sendPw ? { hasKeychainPasswordStdin: true } : {}) });
      writeFileSync(join(root, "job.json"), JSON.stringify(job));
    } else {
      const stage = join(root, "stage");
      cpSync(o.src, join(stage, "src"), { recursive: true, verbatimSymlinks: true });
      cpSync(resolve(dirname(TOOL), ".."), join(stage, "tools", "typescript"), { recursive: true, filter: (f) => basename(f) !== "test" });
      const there = remoteHasCrates(o.winHost, o.winCargoHome, readFileSync(join(o.src, config.cargo.lock), "utf8"));
      console.log(`The crates of this Cargo.lock are ${there ? "already on the PC: not uploaded again" : "not known to be on the PC: uploaded"}.`);
      if (!there) for (const f of ["registry/cache", "registry/index", "git/db"].filter((f) => existsSync(join(o.cargoHome, f)))) cpSync(join(o.cargoHome, f), join(stage, "cargo-home", f), { recursive: true });
      if (job.previous) renameSync(join(root, "previous"), join(stage, "previous"));
      Object.assign(job, { host: o.winHost, winCargoHome: o.winCargoHome, winGradleHome: o.winGradleHome || "", winTargetCacheRoot: o.winTargetCacheRoot });
      writeFileSync(join(root, "job.json"), JSON.stringify(job));
    }
    // The Mac asks for the password on this terminal; beside it the PC writes to a file.
    const log = platform === "windows" && platforms.length > 1 ? join(work, "windows.log") : null;
    if (log) console.log(`The Windows build writes to ${log}`);
    const sendPw = platform === "mac" && variant === "prod" && o.keychainPasswordBuf?.length ? o.keychainPasswordBuf : null;
    halves.push({ platform, root, log, sendPw });
  }
  // One that fails does not stop the other: both are reported together.
  const codes = await Promise.all(halves.map((h) => startHalf(h.platform === "mac" ? "worker" : "windows", h.root, h.log, h.sendPw)));
  const results = {}, failed = [];
  halves.forEach((h, i) => {
    const file = join(h.root, "result.json");
    results[h.platform] = existsSync(file) ? JSON.parse(readFileSync(file, "utf8")) : {};
    if (codes[i] === 0) return;
    const stop = results[h.platform].stop;
    failed.push(`${h.platform}${stop ? ` stopped at ${stop.step}: ${stop.reason}` : " failed"}`);
    if (h.log) console.error(readFileSync(h.log, "utf8").split("\n").slice(-40).join("\n"));
  });
  console.log(`release-build metrics: ${formatReleaseMetrics({ app: cacheIdOf(config), version, variant, commit, results, totalSeconds: Math.round((Date.now() - start) / 1000) })}`);
  if (failed.length) {
    // Several GB that nobody needs; the logs and the other computer's files stay.
    for (const h of halves) for (const f of ["src", "cargo-target"]) rmSync(join(h.root, f), { recursive: true, force: true });
    throw new Error(failed.join("; "));
  }
  return halves;
}

/** `build` and `warm-cache`. Returns each variant's folders. */
async function build(o) {
  const { config, repoDir, version, commit } = o;
  const base = o.work ? resolve(o.work) : mkdtempSync(join(tmpdir(), `${cacheIdOf(config)}-release-${version}-${commit.slice(0, 12)}-`));
  assertEmptyOrNewDir(base);
  mkdirSync(base, { recursive: true });
  o.src = join(base, "src");
  extractCleanArchive(repoDir, commit, o.src, execFileSync, { submodules: config.submodules === true });
  fetchCrates({ config, src: o.src, platforms: o.platforms, cargoHome: o.cargoHome });
  const done = [];
  // DEV first: it is what the devices test while production is still compiling.
  for (const variant of VARIANTS.filter((v) => o.variants.includes(v))) {
    const work = join(base, variant);
    const halves = await buildVariant(o, variant, work);
    if (o.warm) continue;
    const outDir = join(work, `dist-${commit.slice(0, 12)}`), metaDir = join(work, `meta-${commit.slice(0, 12)}`);
    mkdirSync(outDir);
    for (const h of halves) for (const f of readdirSync(join(h.root, "out"))) {
      if (existsSync(join(outDir, f))) throw new Error(`both computers made ${f}`);
      copyFileSync(join(h.root, "out", f), join(outDir, f));
    }
    const { filesSha256 } = writeChecksums(outDir, metaDir);
    const tree = execFileSync("git", ["-C", repoDir, "rev-parse", `${commit}^{tree}`], { encoding: "utf8" }).trim();
    writeFileSync(join(metaDir, "build-meta.json"), `${JSON.stringify({ app: cacheIdOf(config), version, variant, commit, tree, filesSha256, files: readdirSync(outDir).sort() }, null, 2)}\n`);
    for (const h of halves) rmSync(h.root, { recursive: true, force: true });
    if (variant === "dev" && o.platforms.includes("mac")) {
      for (const app of appsOnPlatform(config, "mac")) console.log(`KS_DEV_DMG=${join(outDir, fileName(app, "mac", "dev", version))}`);
    }
    console.log(`release-build ${variant}: files=${outDir} meta=${metaDir} files-sha256=${filesSha256}`);
    done.push({ variant, outDir, metaDir });
  }
  rmSync(o.src, { recursive: true, force: true });
  return done;
}

// ----- the rehearsal -----

/**
 * What a release does before and after its build, tried with stand-ins: signing (a throw-away app,
 * with the real key), the previous release, the updater, the checksums, the update signature (a
 * throw-away key) and the checks after publishing. Builds and publishes nothing.
 */
export function rehearse({ config, repoDir, version, platforms, repo, keychain, refApp, signing = true }, { exec = execFileSync, sign = withSigningKeychain, passwordBuffer = null } = {}) {
  const dir = mkdtempSync(join(tmpdir(), "ks-rehearsal-"));
  const problems = [];
  const attempt = (name, fn) => {
    try { fn(); console.log(`rehearsal: ${name}: OK`); } catch (e) { problems.push(`${name}: ${String(e?.message || e).split("\n")[0]}`); }
  };
  const quiet = { encoding: "utf8", stdio: ["ignore", "pipe", "inherit"] };
  try {
    if (signing && platforms.includes("mac")) attempt("signing", () => {
      const macApps = appsOnPlatform(config, "mac");
      const prepared = macApps.map((targetApp) => {
        const appDir = join(dir, basename(targetApp.mac.bundle.prod));
        const program = basename(appDir, ".app");
        mkdirSync(join(appDir, "Contents", "MacOS"), { recursive: true });
        copyFileSync("/usr/bin/true", join(appDir, "Contents", "MacOS", program));
        writeFileSync(join(appDir, "Contents", "Info.plist"), `<?xml version="1.0" encoding="UTF-8"?>\n<plist version="1.0"><dict><key>CFBundleIdentifier</key><string>${targetApp.bundleId || "com.ks.rehearsal"}</string><key>CFBundleExecutable</key><string>${program}</string><key>CFBundlePackageType</key><string>APPL</string><key>CFBundleShortVersionString</key><string>${version}</string></dict></plist>\n`);
        return { targetApp, appDir };
      });
      sign(keychain, (path) => {
        const identity = resolveKeychainSigningIdentity(path, { requireTrusted: true, exec });
        for (const { targetApp, appDir } of prepared) {
          const checkRefApp = !isMultiApp(config) ? refApp : targetApp.mac?.installed;
          const match = verifyInstalledAppCert({ keychainCertSha256: identity.sha256, keychainSha1: identity.sha1, refApp: checkRefApp, version, firstSigned: targetApp.mac?.firstSigned, exec });
          if (!match.ok) throw new Error(`${isMultiApp(config) ? `${targetApp.name}: ` : ""}${match.problem}`);
          const own = stepsOf({ steps: { "mac.sign": (targetApp.steps["mac.sign"] ?? []).filter((s) => s.rehearse) } }, "mac.sign", { platform: "mac", variant: "prod" }, { version, variant: "prod", target: dir, out: dir, file: dir, bundle: appDir, identity: identity.sha1 });
          if (own.length) for (const s of own) exec(s.run[0], s.run.slice(1), { cwd: join(repoDir, s.in), stdio: "inherit" });
          else exec("codesign", ["--force", "--sign", identity.sha1, appDir], { stdio: "inherit" });
          exec("codesign", ["--verify", "--deep", "--strict", appDir], { stdio: "inherit" });
        }
      }, passwordBuffer ? { passwordBuffer } : undefined);
    });
    const files = join(dir, "files"), meta = join(dir, "meta");
    mkdirSync(files);
    const names = [];
    for (const targetApp of appsOf(config)) for (const p of platforms) {
      if (targetApp.files?.[p]) names.push(fileName(targetApp, p, "prod", version));
    }
    for (const name of names) writeFileSync(join(files, name), `a stand-in for ${name}\n`);
    let digest = "";
    attempt("checksums", () => {
      const made = writeChecksums(files, meta);
      digest = made.filesSha256;
      const wrong = verifyOwnBuildFiles(files, made.sumsText, digest, names);
      if (wrong.length) throw new Error(wrong.join("; "));
    });
    const tag = platforms.length === platformsOf(config).length ? `v${version}` : `${platforms[0]}-v${version}`;
    const assets = [...names, "SHA256SUMS"].map((name) => ({ name, digest: `sha256:${sha256File(name === "SHA256SUMS" ? join(meta, name) : join(files, name))}`, download_count: 0, size: 1, browser_download_url: `https://github.com/${repo}/releases/download/${tag}/${name}` }));
    writeFileSync(join(meta, "release.json"), JSON.stringify({ id: 0, tag_name: tag, draft: true, prerelease: false, assets }));
    const verifyApps = desktopAppsForVerify(config);
    const appsArgs = verifyApps ? ["--apps", JSON.stringify(verifyApps)] : [];
    const verify = (command, ...more) => exec(process.execPath, [VERIFY, command, "--dir", dir, "--repo", repo, "--tag", tag, "--version", version, ...appsArgs, ...more], quiet);
    attempt("the list of releases", () => writeFileSync(join(meta, "releases.json"), exec("gh", ["api", `repos/${repo}/releases?per_page=100`, "--jq", "[.[] | select(.draft | not)]"], quiet)));
    attempt("the previous release", () => verify("previous", "--previous", join(dir, "previous")));
    attempt("the updater", () => verify("updater"));
    attempt("the check after publishing", () => verify("published", "--rehearse"));
    attempt("the download baseline", () => verify("baseline", "--rehearse"));
    attempt("the update signature", () => {
      const signer = join(dirname(TOOL), "update-sign.mjs"), key = join(dir, "throw-away.pem");
      const publicKey = /[A-Za-z0-9+/=]{56,}/.exec(exec(process.execPath, [signer, "keygen", key], quiet))?.[0];
      if (!publicKey) throw new Error("no throw-away key was made");
      const sums = join(meta, "SHA256SUMS");
      exec(process.execPath, [signer, "sign", sums, `${sums}.sig`, "--public-keys", publicKey], { ...quiet, env: { ...process.env, KS_UPDATE_KEY: readFileSync(key, "utf8") } });
    });
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
  return problems;
}

// ----- the command line -----

function parseFlags(argv) {
  const out = {};
  for (let i = 0; i < argv.length; i++) {
    if (!argv[i].startsWith("--")) throw new Error(`unknown argument: ${argv[i]}`);
    const key = argv[i].slice(2);
    if (i + 1 < argv.length && !argv[i + 1].startsWith("--")) out[key] = argv[++i];
    else out[key] = true;
  }
  return out;
}

function rehearsed(problems) {
  for (const p of problems) console.error(`ERROR: ${p}`);
  console.log(`release-build rehearse: ${problems.length ? `${problems.length} problem(s)` : "OK"}. Nothing was built or published.`);
  return problems.length ? 1 : 0;
}

const NEEDS = {
  plan: ["version"], build: ["version"], rehearse: ["version"], checksums: ["files", "meta"], "record-status": ["commit", "files", "meta"],
  "check-pre-tag": ["commit", "platforms"], "upload-draft": ["tag", "title", "notes", "files", "meta"], "verify-draft": ["tag", "files"], "verify-dist": ["dist"],
  "check-workflows": ["run"], "desktop-apps": [], "fetch-draft": ["repo", "tag", "files", "meta"], "attach-signature": ["repo", "meta"], "publish-draft": ["repo", "tag", "sha", "meta"], worker: ["root"], windows: ["root"], preflight: [], "warm-cache": [],
};

async function main(argv) {
  const [cmd, ...rest] = argv;
  const o = parseFlags(rest);
  const needs = Object.hasOwn(NEEDS, cmd ?? "") ? NEEDS[cmd] : null;
  const missing = (needs ?? []).filter((k) => typeof o[k] !== "string");
  if (!needs || missing.length) {
    console.error(needs ? `${cmd}: missing ${missing.map((k) => `--${k}`).join(", ")}` : `usage: release-build.mjs <${Object.keys(NEEDS).filter((k) => k !== "worker" && k !== "windows").join("|")}> (see the top of the file)`);
    return 2;
  }
  // The two halves, started by `build`: everything they need is in their folder.
  if (cmd === "worker" || cmd === "windows") {
    const root = resolve(o.root), job = JSON.parse(readFileSync(join(root, "job.json"), "utf8"));
    if (cmd === "windows") { buildOnWindows(root, job); return 0; }
    // On the PC the checked downloads came along; they replace nothing that Cargo.lock does not name.
    const came = join(root, "cargo-home");
    if (existsSync(came)) { forgetCheckedLock(job.cargoHome); cpSync(came, job.cargoHome, { recursive: true, force: true }); rmSync(came, { recursive: true, force: true }); }
    const passwordBuffer = job.hasKeychainPasswordStdin ? await readStdinBuffer() : null;
    try {
      await buildHere(root, job, { passwordBuffer });
    } finally {
      if (passwordBuffer) passwordBuffer.fill(0);
    }
    return 0;
  }
  if (cmd === "checksums") { console.log(`files-sha256=${writeChecksums(o.files, o.meta).filesSha256}`); return 0; }
  if (cmd === "check-workflows") {
    const res = checkReferencedWorkflows(JSON.parse(readFileSync(o.run, "utf8")), o["expected-sha"] || null);
    for (const p of res.problems) console.error(`ERROR: ${p}`);
    if (res.ok) console.log(`release-build check-workflows: OK (${res.count} workflows at ${res.sha})`);
    return res.ok ? 0 : 1;
  }

  // These run no code and read no file of the app.
  if (cmd === "fetch-draft") {
    const { id, names } = fetchDraft({ repo: o.repo, tag: o.tag, filesDir: o.files, metaDir: o.meta });
    console.log(`release-build fetch-draft: OK (${o.tag} is release ${id}: ${names.join(", ")})`);
    return 0;
  }
  if (cmd === "attach-signature") { console.log(`release-build attach-signature: OK (release ${attachSignature({ repo: o.repo, metaDir: o.meta })})`); return 0; }
  if (cmd === "publish-draft") { console.log(`release-build publish-draft: OK (${o.tag}, release ${await publishDraft({ repo: o.repo, tag: o.tag, sha: o.sha, metaDir: o.meta })})`); return 0; }

  const repoDir = resolve(typeof o["repo-dir"] === "string" ? o["repo-dir"] : ".");
  const config = loadConfig(typeof o.config === "string" ? resolve(o.config) : join(repoDir, "release-build.json"));
  if (cmd === "desktop-apps") {
    const verifyApps = desktopAppsForVerify(config);
    if (verifyApps) console.log(JSON.stringify(verifyApps));
    return 0;
  }
  const repo = o.repo || config.repo;
  const version = o.version ?? "0.0.0";
  if (!/^\d+\.\d+\.\d+$/.test(version)) throw new Error(`invalid version: ${version}`);
  const variants = String(o.variant || "prod").split(",");
  if (variants.some((v) => !VARIANTS.includes(v))) throw new Error("--variant: prod, dev or dev,prod");
  const platforms = platformsOf(config, o.platform || (cmd === "warm-cache" ? "windows" : "all"));
  if (cmd === "warm-cache" && platforms.join() !== "windows") throw new Error("only Windows keeps compiled code");

  if (cmd === "plan") {
    const values = { version, target: "<target>", out: "<out>", bundle: "<app>", identity: "<certificate's SHA-1>" };
    for (const app of appsOf(config)) {
      if (isMultiApp(config)) console.log(`[${app.app}] ${app.name}${app.fileInfix ? ` (${app.fileInfix})` : ""}`);
      for (const variant of variants) for (const platform of platforms) {
        if (!app.files?.[platform]) continue;
        console.log(`${platform} ${variant}: ${fileName(app, platform, variant, version)}`);
        for (const section of SECTIONS.filter((s) => !s.includes(".") || s.startsWith(`${platform}.`))) {
          for (const s of stepsOf(app, section, { platform, variant }, { ...values, variant, file: `<out>/${fileName(app, platform, variant, version)}` })) console.log(`  ${section}${s.beside ? " (beside the app)" : ""}: ${s.in === "." ? "" : `(in ${s.in}) `}${s.run.join(" ")}`);
        }
      }
    }
    return 0;
  }
  if (cmd === "record-status") {
    const res = recordReleaseFilesStatus({ repo, commit: o.commit, filesDir: o.files, metaDir: o.meta, repoDir });
    console.log(`release-build record-status: OK (${res.commit}: ${res.description})`);
    return 0;
  }
  if (cmd === "check-pre-tag") {
    const res = checkPreTagDeviceRound({ repo, commit: o.commit, platforms: o.platforms.split(/[\s,]+/).filter(Boolean), repoDir });
    if (!res.ok) { console.error(`ERROR: ${res.reason}`); return 1; }
    console.log(`release-build check-pre-tag: OK (${res.sha}: ${res.description})`);
    return 0;
  }
  if (cmd === "verify-dist") {
    const res = verifyDistForTree({ distDir: o.dist, metaDir: o.meta || "", repoDir, commit: o.commit || "HEAD", variant: o.variant || "" });
    for (const p of res.problems) console.error(`ERROR: ${p}`);
    if (res.ok) console.log(`release-build verify-dist: OK (tree=${res.tree} variant=${res.variant} files-sha256=${res.filesSha256})`);
    return res.ok ? 0 : 1;
  }
  if (cmd === "verify-draft") {
    const res = verifyDraftDir({ requiredNames: expectedPrimaryFiles(config, o.tag, o.platform || "all"), filesDir: o.files, expectedFilesSha256: o["expected-files-sha256"] || "", repo, sha: o.sha || "", repoDir });
    for (const p of res.problems) console.error(`ERROR: ${p}`);
    if (res.ok) console.log(`release-build verify-draft: OK (files-sha256=${res.filesSha256}${o.sha ? "" : "; the commit status was not asked for"})`);
    return res.ok ? 0 : 1;
  }
  if (cmd === "upload-draft") {
    const names = expectedPrimaryFiles(config, o.tag).filter((n) => !existsSync(join(o.files, n)));
    if (names.length) { console.error(`ERROR: missing ${names.join(", ")}`); return 1; }
    const res = uploadDraftRelease({ repo, tag: o.tag, title: o.title, notesFile: o.notes, filesDir: o.files, metaDir: o.meta, target: o.target || "" });
    console.log(`release-build upload-draft: OK (${res.repo} ${res.tag}, ${res.assetCount} assets)`);
    return 0;
  }

  if (cmd === "rehearse" && o["at-github"]) return rehearsed(rehearse({ config, repoDir, version, platforms, repo, signing: false }));

  // preflight, build, warm-cache, rehearse: on this Mac, and the PC.
  const pf = runPreflight({ repoDir, commit: o.commit || "HEAD", config, platforms });
  for (const p of pf.problems) console.error(`ERROR: ${p}`);
  if (!pf.ok) return 1;
  const winHost = o["win-host"] || DEFAULT_WIN_HOST;
  if (!/^[\w.-]+$/.test(winHost)) throw new Error(`not an SSH host name: ${winHost}`);
  if (cmd === "preflight" ? o["win-host"] : platforms.includes("windows")) runRemoteWindowsPreflight(winHost);
  const keychain = o.keychain || DEFAULT_KEYCHAIN;
  const refApp = o["ref-app"] || config.mac?.installed;
  const signs = platforms.includes("mac") && (cmd === "rehearse" ? !o["no-signing"] : cmd === "build" && variants.includes("prod"));
  let keychainPasswordBuf = null;
  try {
    if (signs) {
      for (const targetApp of appsOnPlatform(config, "mac")) {
        preflightMacSigningCert({ keychainName: keychain, refApp: !isMultiApp(config) ? refApp : targetApp.mac?.installed, version, firstSigned: targetApp.mac?.firstSigned });
      }
      if (process.stdin.isTTY) {
        keychainPasswordBuf = await captureAndVerifyKeychainPassword(keychain);
      }
    }
    if (cmd === "rehearse") return rehearsed(rehearse({ config, repoDir, version, platforms, repo, keychain, refApp, signing: !o["no-signing"] }, { passwordBuffer: keychainPasswordBuf }));
    if (cmd !== "preflight") {
      const id = cacheIdOf(config);
      const useGradleHome = config.gradle?.isolatedHome === true || typeof o["gradle-home"] === "string" || typeof o["win-gradle-home"] === "string";
      await build({
        config, repoDir, repo, version, commit: pf.commit, platforms, variants, warm: cmd === "warm-cache", work: o.work, winHost, keychain, refApp, keychainPasswordBuf,
        cargoHome: o["cargo-home"] || join(homedir(), "Library/Caches", `ks-release-cargo-home-${id}`),
        winCargoHome: o["win-cargo-home"] || `C:/ks-release-cargo-home/${id}`,
        gradleHome: useGradleHome ? (typeof o["gradle-home"] === "string" ? o["gradle-home"] : join(homedir(), "Library/Caches", `ks-release-gradle-home-${id}`)) : "",
        winGradleHome: useGradleHome ? (typeof o["win-gradle-home"] === "string" ? o["win-gradle-home"] : `C:/ks-release-gradle-home/${id}`) : "",
        winTargetCacheRoot: o["no-target-cache"] ? "" : o["win-target-cache"] || `C:/ks-release-target-cache/${id}`,
      });
    }
  } finally {
    if (keychainPasswordBuf) {
      keychainPasswordBuf.fill(0);
      keychainPasswordBuf = null;
    }
  }
  console.log(`release-build ${cmd}: OK (commit ${pf.commit})`);
  return 0;
}

if (process.argv[1] && realpathSync(TOOL) === realpathSync(process.argv[1])) {
  let code;
  try { code = await main(process.argv.slice(2)); } catch (e) { console.error(`ERROR: ${e.message}`); code = 1; }
  process.exit(code);
}
