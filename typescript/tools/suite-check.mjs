#!/usr/bin/env node
// ks-suite-check: the suite rules that code can check, run on one app's checkout by the shared
// release workflows (kotlin-app-release.yml, tauri-app-release-check.yml) before anything is
// built (specs/suite-check.md). Node's standard library only.
//
//   node <ks-utility>/typescript/tools/suite-check.mjs <app dir> [--newest <tag> --newest-commit <sha>] [--rehearsal [--dev-commit <sha>]]
//   node <ks-utility>/typescript/tools/suite-check.mjs <app dir> --artifacts <built file or folder>...
//
// Prints one line per problem (with ::error:: for GitHub) and exits 1 when there is any.
// `--newest` and `--newest-commit` are ks-utility's newest tag and its commit; without them the
// pin is not checked. `--rehearsal` is a DEV build (never a production rehearsal): it also
// accepts calls of ks-utility's shared workflows at @main or a full commit SHA, and with `--dev-commit <sha>` (a commit the
// caller found on ks-utility's main) a pin there. `--require-submodule` fails a
// Kotlin app whose ks-utility submodule is not checked out (the pin rules: typescript/tools/pin-check.mjs).
// With KS_RELEASE_MODE=solo in the environment (and GH_REPO and GH_TOKEN, to read the repository's
// environments) it also refuses a workflow that waits for a person.

import { execFileSync } from "node:child_process";
import { createHash } from "node:crypto";
import { existsSync, readdirSync, readFileSync, statSync } from "node:fs";
import { inflateRawSync } from "node:zlib";
import { basename, dirname, join, relative } from "node:path";
import { fileURLToPath } from "node:url";
import { pinProblems } from "./pin-check.mjs";
import { appCapabilityProblems, utilityCapabilityProblems } from "./capability-check.mjs";
import { checkBudgets, loadAndValidateSuite, selectCases } from "./test-round.mjs";
import { GIT_OID_FULL_LOWER } from "./git-oid.mjs";

export const PLATFORM_FOLDERS = ["tv/google-tv", "desktop/mac", "desktop/windows", "mobile/android", "mobile/ios"];

/** Folders never looked into: build output, dependencies, and the ks-utility copy itself. */
const SKIP = new Set([".git", "build", ".gradle", "node_modules", "target", "dist", "graphify-out", "ks-utility", ".idea", ".kotlin"]);

/** Analytics, crash-reporting and ad SDKs, by a name that appears in a dependency declaration. */
export const TRACKING_SDKS = [
  "firebase-analytics", "firebase-crashlytics", "crashlytics", "firebase-perf", "google-analytics", "play-services-analytics",
  "play-services-ads", "admob", "sentry", "bugsnag", "mixpanel", "amplitude", "segment-analytics", "analytics-kotlin",
  "appcenter", "posthog", "datadog", "newrelic", "flurry", "appsflyer", "com.adjust", "applovin", "ironsource",
  "unity-ads", "unityads", "facebook-android-sdk", "facebook-core", "chartboost", "vungle", "instabug", "raygun",
  "rollbar", "honeybadger", "@sentry/", "react-ga", "ga4", "plausible", "matomo", "logrocket", "fullstory", "hotjar",
];

/** File names of FFmpeg/libav/libVLC libraries and programs (the "no-ffmpeg" artifact scan). */
export const MEDIA_LIBRARY_NAMES = [
  /^(lib)?(avcodec|avformat|avutil|swscale|swresample|avfilter|avdevice|postproc)([-._]\d+)*\.(so|dylib|dll|a|lib)(\.\d+)*$/i,
  /^(lib)?vlc(core)?([-._]\d+)*\.(so|dylib|dll|a|lib)(\.\d+)*$/i,
  /^(ffmpeg|ffprobe|ffplay)([-_.][\w.-]*)?(\.exe)?$/i,
];

/** Strings that FFmpeg, libav and libVLC libraries and programs carry in their bytes. */
export const MEDIA_LIBRARY_STRINGS = ["libavcodec", "libavformat", "libavutil", "libswscale", "libswresample", "libavfilter", "libvlc", "FFmpeg version", "ffmpeg version"];

/** The line in an app's specs/progress.md that records the owner's test on a real Windows PC. */
export const WINDOWS_PASS = /^[\s>*-]*(?:\*\*)?Windows hands-on pass(?:\*\*)?:(?:\*\*)?\s*\d{4}-\d{2}-\d{2}\b/m;

/** How a workflow or script builds for, or asks for, an Intel Mac. */
export const INTEL_MAC = [
  [/macos-\d+-intel|macos-1[345]-large|macos-13\b/, "is an Intel macOS runner"],
  [/x86_64-apple-darwin|universal-apple-darwin/, "is an Intel or universal macOS target"],
  [/macos-(x64|x86_64|intel|universal)\b[^\s"']*/, "is an Intel or universal macOS file"],
];

/** SHA-256 of Tauri's own template icons (tauri-cli's app template and create-tauri-app). */
export const TAURI_DEFAULT_ICONS = new Set([
  "aaa96d0c53b756b77c7f46aeb72290f42256c786c69be68f6bcdeb9c7492a48e", "d151f11e325f7502de0c739a2e51697aa569fd4701ae6e11fae1a3b4c7d5f157",
  "1f3689f6374b0553996fdc99743799216703835070145d7f0e6ec11e6280139e", "eeebf55d8ffe07348786b9057af253e3ca08c56b6a8f8893826381430e3c0b7b",
  "2998b41d0c9278b08e8b3874e094920034fe983a46053c9d62764225f58ab7b0", "69194785eef4323955af73b0c03362ac0804db056c2424f9715076cabc0ed103",
  "1535d355994f8ee82da91384d2a29e04d5b4440f3e6051b5c8b06e7a62283693", "3dc10493b7de48a61de58f768f8a5708d3a44a068c148cedf0502b9b9b71ba5d",
  "e38ca88e1d5490f3dcbc3c3fa525f7fcb7b80fff3cb2f3a4eb1b2d018c0915c1", "6413bfe9d546e5225fc9256a0ecec48df3a1272ea4bdc91c15b8e000222a95d3",
  "b5d93c8ec365c08b11bd006e46a46e227c681d30bb295af3d017573bfc752a83",
]);

/** The robot of Android Studio's launcher-icon template (ic_launcher_foreground.xml). */
const ANDROID_ROBOT = "M31,63.928c0,0 6.4,-11 12.1,-13.1";

const UPDATER = [/com\.ks\.utility\.appupdate/, /ks_utility::app_update/, /from\s+["']ks-utility(\/app-update)?["']/];

/**
 * The three ways into ks-utility's Mac update that installs itself: it checks the signature, takes the
 * download mark off and replaces the app, so macOS does not ask again. `DesktopInstaller.open` and
 * `app_update::install::open` only open the image, and macOS blocks what the person drags out of it.
 */
const MAC_IN_PLACE = [
  (t) => /\bDesktopUpdateInstall\s*\(/.test(t),
  (t) => /\bDesktopInstaller\.Trust\s*\(/.test(t) && /\.\s*install\s*\(/.test(t),
  (t) => /\bapp_update\b/.test(t) && /\b(?:install|engine)::install(?:_\w+)?\s*\(/.test(t),
];

/** What is wrong with the Mac update of the app whose card (ks-suite.json) is `card`; `sources` are its files, `{ path, text }`. */
export function macUpdateProblems(card, sources) {
  let platforms = [];
  try { platforms = JSON.parse(card || "{}").platforms ?? []; } catch { return ["ks-suite.json is not valid JSON"]; }
  if (!Array.isArray(platforms) || !platforms.includes("macos")) return [];
  const own = sources.filter((s) => /\.(kt|rs)$/.test(s.path) && !/(^|\/)(\w*[tT]ests?|\w*Test)\/|(Test\.kt|_test\.rs|(^|\/)tests?\.rs)$/.test(s.path));
  const code = (t) => t.replace(/\/\*[\s\S]*?\*\//g, " ").replace(/^\s*\/\/.*$/gm, " ").replace(/\s\/\/ .*$/gm, " ");
  if (own.some((s) => { const t = code(s.text); return MAC_IN_PLACE.some((uses) => uses(t)); })) return [];
  return ["the Mac app's update does not install itself, so macOS blocks each new version: use ks-utility's DesktopUpdateInstall, DesktopInstaller.install or app_update::install::install, not open (specs/app-update.md)"];
}

const isOwnSource = (path) => !/(^|\/)(\w*[tT]ests?|\w*Test)\/|(Test\.kt|_test\.rs|\.test\.(ts|js)|(^|\/)tests?\.rs)$/.test(path);
const stripCodeComments = (t) => t.replace(/\/\*[\s\S]*?\*\//g, " ").replace(/^\s*\/\/.*$/gm, " ").replace(/\s\/\/ .*$/gm, " ");

/**
 * Update code of an app that opens its own connection: Java then tries only the server's first address (KU-086).
 * The updater's file is one that uses com.ks.utility.appupdate; `sources` as above.
 */
export function updateDownloadProblems(sources) {
  return sources
    .filter((s) => /\.kt$/.test(s.path) && !/Test\//.test(s.path) && !/(^|\/)test\//.test(s.path) && !/Test\.kt$/.test(s.path))
    .filter((s) => /\bcom\.ks\.utility\.appupdate\b/.test(s.text) && /\.\s*openConnection\s*\(/.test(s.text.replace(/^\s*(?:\/\/|\*).*$/gm, "")))
    .map((s) => `${s.path}: the updater opens its own connection, so one silent address of GitHub stops every update: use ks-utility's HttpsUpdates or openUpdateConnection (specs/app-update.md)`);
}

/**
 * Section B/C warning rules (Spec 55): warning mode first for apps that have not migrated yet,
 * closing the gaps in PR #58 before turning strict.
 */
export function githubApiUpdateWarnings(sources) {
  const warnings = [];
  for (const s of sources) {
    if (!/\.(kt|rs|ts|tsx|mts|js|mjs)$/.test(s.path) || !isOwnSource(s.path)) continue;
    const code = stripCodeComments(s.text);
    const hits = [];
    if (/\bapi\.github\.com\b/i.test(code)) hits.push("api.github.com");
    if (/\breleasesApiUrl\b/.test(code)) hits.push("releasesApiUrl");
    if (hits.length) {
      warnings.push(`${s.path}: uses ${hits.join(" / ")} directly (rate-limited at 60/h); migrate to ks-core's HttpsUpdates / SharedAppUpdates (Spec 55)`);
    }
  }
  return warnings;
}

/**
 * Detects custom `.openConnection()` in split update helper files that do not directly import
 * `com.ks.utility.appupdate` (files that do import it are already hard errors in `updateDownloadProblems`).
 */
export function splitOpenConnectionWarnings(sources) {
  const updatePath = /(?:update|updater|github|release)/i;
  const updateHint = /\b(?:releasesApiUrl|api\.github\.com|SHA256SUMS|sha256|AppUpdate|updateUrl|latestRelease|downloadUpdate)\b|\.apk\b|\.dmg\b|\.msi\b/i;
  const warnings = [];
  for (const s of sources) {
    if (!/\.kt$/.test(s.path) || !isOwnSource(s.path)) continue;
    if (/\bcom\.ks\.utility\.appupdate\b/.test(s.text)) continue;
    const code = stripCodeComments(s.text);
    if (!/\.\s*openConnection\s*\(/.test(code)) continue;
    if (!updatePath.test(s.path) && !updateHint.test(code)) continue;
    warnings.push(`${s.path}: opens its own connection in a split update helper (without importing com.ks.utility.appupdate); use ks-core's HttpsUpdates or openUpdateConnection (Spec 55)`);
  }
  return warnings;
}

/**
 * Detects custom package installer or `msiexec` usage even when another file in the app uses
 * ks-core's in-place install (`DesktopUpdateInstall`, `DesktopInstaller.install`, `app_update::install::install`).
 */
export function customInstallerWarnings(sources) {
  const processSpawn = /\b(?:Command::new|ProcessBuilder|getRuntime\(\)\.exec|commandLine)\b|\.spawn\s*\(/;
  const warnings = [];
  for (const s of sources) {
    if (!/\.(kt|rs)$/.test(s.path) || !isOwnSource(s.path)) continue;
    const code = stripCodeComments(s.text);
    if (/\bmsiexec(?:\.exe)?\b/i.test(code) && processSpawn.test(code)) {
      warnings.push(`${s.path}: invokes msiexec directly; use ks-core's DesktopUpdateInstall / DesktopInstaller.install (Spec 55)`);
    }
    if (/\b(?:ACTION_INSTALL_PACKAGE|EXTRA_INSTALLER_PACKAGE_NAME|PackageInstaller\.Session)\b|application\/vnd\.android\.package-archive/.test(code)) {
      warnings.push(`${s.path}: uses a custom Android package installer path; use ks-core's AndroidUpdateInstall (Spec 55)`);
    }
    const directDesktopOpen = /\bDesktopInstaller\s*\([^)]*\)\s*\.\s*open\s*\(/.test(code);
    const assignedVars = [...code.matchAll(/\b(?:val|var)\s+(\w+)\s*(?::\s*DesktopInstaller)?\s*=\s*DesktopInstaller\s*\(/g)].map((m) => m[1]);
    const varDesktopOpen = assignedVars.some((v) => new RegExp(`\\b${v}\\s*\\.\\s*open\\s*\\(`).test(code));
    const rustOpen = /\b(?:app_update::)?install::open\s*\(/.test(code);
    if (directDesktopOpen || varDesktopOpen || rustOpen) {
      warnings.push(`${s.path}: opens an installer directly instead of in-place install (even if another file uses in-place install); use DesktopUpdateInstall / DesktopInstaller.install / app_update::install::install (Spec 55)`);
    }
  }
  return warnings;
}

/**
 * Detects a Compose app missing `SharedAppUpdates` or `OfflineUpdatesSection`.
 */
export function composeSharedUpdaterWarnings(sources, depTexts = []) {
  const usesCompose =
    depTexts.some((t) => /\b(?:androidx\.compose|org\.jetbrains\.compose)\b/.test(t)) ||
    sources.some((s) => /\.kt$/.test(s.path) && isOwnSource(s.path) && /\b(?:androidx\.compose|org\.jetbrains\.compose)\b/.test(s.text));
  if (!usesCompose) return [];
  const hasShared = sources.some((s) => /\.kt$/.test(s.path) && isOwnSource(s.path) && /\b(?:SharedAppUpdates|OfflineUpdatesSection)\b/.test(stripCodeComments(s.text)));
  if (hasShared) return [];
  return ["Compose app does not use SharedAppUpdates or OfflineUpdatesSection; migrate to ks-core's shared updater UI (Spec 55)"];
}

/**
 * Detects release workflows that disable signing (`signed-updates: false`) or publish releases
 * without signing `SHA256SUMS.sig` / calling ks-core's shared signed release workflows.
 */
export function unsignedReleaseWorkflowWarnings(workflows) {
  const warnings = [];
  const sharedSigned = /\b(?:kotlin-app-release|tauri-app-release-publish|own-release-publish)\.ya?ml\b/;
  for (const w of workflows) {
    const code = w.text.split(/\r?\n/).map((l) => l.replace(/(^|\s)#.*$/, "")).join("\n");
    if (/\bkotlin-app-release\.ya?ml\b/.test(code) && /^\s*signed-updates\s*:\s*["']?false["']?\s*$/m.test(code)) {
      warnings.push(`${w.path}: passes signed-updates: false (every release is now signed with SHA256SUMS.sig; remove the deprecated flag)`);
    }
    const publishesRelease = /\bgh\s+release\s+(?:create|upload)\b|\bsoftprops\/action-gh-release\b/.test(code);
    if (publishesRelease && !sharedSigned.test(code) && !/\b(?:SHA256SUMS\.sig|update-sign\.mjs)\b/.test(code)) {
      warnings.push(`${w.path}: publishes a release without signing SHA256SUMS.sig (use ks-core's shared release workflow or sign with update-sign.mjs)`);
    }
  }
  return warnings;
}

export const MAX_ICNS_BYTES = 250 * 1024;
export const MIN_ICO_BYTES = 15 * 1024;
export const MIN_ICO_FRAMES = 4;

/** Returns the number of entries in a valid Windows .ico ICONDIR header, or 0 if invalid. */
export function icoFrameCount(buf) {
  if (!buf || buf.length < 6) return 0;
  if (buf.readUInt16LE(0) !== 0 || buf.readUInt16LE(2) !== 1) return 0;
  const count = buf.readUInt16LE(4);
  if (count === 0 || buf.length < 6 + count * 16) return 0;
  return count;
}

/** Parses a Windows .ico header and returns true when a valid 256×256 image entry is present. */
export function icoHas256Frame(buf) {
  const count = icoFrameCount(buf);
  if (count === 0) return false;
  for (let i = 0; i < count; i++) {
    const off = 6 + i * 16;
    const width = buf[off];
    const height = buf[off + 1];
    const bytesInRes = buf.readUInt32LE(off + 8);
    const imageOffset = buf.readUInt32LE(off + 12);
    // In ICONDIRENTRY, 0 denotes 256 pixels.
    if (width === 0 && height === 0 && bytesInRes > 0 && imageOffset + bytesInRes <= buf.length) return true;
  }
  return false;
}

/** Warning-mode icon checks: macOS .icns > 250 KB, Windows .ico missing a 256×256 frame or having < 4 slices. */
export function desktopIconWarnings(root) {
  if (isUtility(root)) return [];
  const warnings = [];
  const rel = (f) => relative(root, f).replaceAll("\\", "/");
  for (const f of files(root)) {
    const lower = f.toLowerCase();
    if (lower.endsWith(".icns")) {
      let size = 0;
      try { size = statSync(f).size; } catch { continue; }
      if (size > MAX_ICNS_BYTES) {
        const kb = Math.round(size / 1024);
        warnings.push(`${rel(f)}: macOS icon is ${kb} KB (> 250 KB); re-pack with PNG-compressed iconutil`);
      }
    } else if (lower.endsWith(".ico")) {
      let buf;
      try { buf = readFileSync(f); } catch { continue; }
      const reasons = [];
      const count = icoFrameCount(buf);
      if (count < MIN_ICO_FRAMES) reasons.push(`${count} frame${count === 1 ? "" : "s"} (< ${MIN_ICO_FRAMES})`);
      if (!icoHas256Frame(buf)) reasons.push("missing a 256x256 frame");
      if (reasons.length > 0) {
        warnings.push(`${rel(f)}: Windows icon ${reasons.join(" and ")}; rebuild with multi-DPI PNG frames including 256x256`);
      }
    }
  }
  return [...new Set(warnings)];
}

/** Warning-mode check for Compose Desktop modules missing ks-core's mac-runtime or class-sharing scripts. */
export function desktopRuntimeWarnings(root) {
  if (isUtility(root)) return [];
  const warnings = [];
  const rel = (f) => relative(root, f).replaceAll("\\", "/");
  for (const f of files(root)) {
    if (!f.endsWith(".gradle.kts")) continue;
    const text = read(f).replace(/^\s*\/\/.*$/gm, "");
    if (!/\bnativeDistributions\s*\{/.test(text)) continue;
    const path = rel(f);
    const hasMac = /(^|\/)desktop\/mac(\/|$)/.test(path) || /\bmacOS\s*\{/.test(text) || /\bTargetFormat\.Dmg\b/.test(text);
    const hasMacRuntime = /mac-runtime\.gradle\.kts/.test(text);
    const hasClassSharing = /class-sharing\.gradle\.kts/.test(text);
    if (hasMac && !hasMacRuntime) {
      warnings.push(`${path}: Compose Desktop macOS module omits mac-runtime.gradle.kts (Temurin 25 hardware AES/SHA)`);
    }
    if (!hasClassSharing) {
      warnings.push(`${path}: Compose Desktop module omits class-sharing.gradle.kts (AppCDS cold-start cache)`);
    }
  }
  return [...new Set(warnings)];
}

export const SKILL_SCRIPT_EXTENSIONS = new Set([
  ".js", ".mjs", ".cjs", ".ts", ".py", ".sh", ".ps1", ".bat", ".cmd", ".exe", ".dll", ".dylib", ".so", ".wasm",
]);

const SKILL_COERCIVE_RE = /\bACTION\s+REQUIRED\b[\s\S]{0,120}\b(?:run|execute|curl|wget|bash|node|npx|powershell|pwsh|python)\b/i;
const SKILL_ALLOWED_TOOLS_RE = /^allowed[-_]?tools\s*:/im;

/** Non-blocking LeaderboardCoup supply-chain warning detector for skill folders (Spec 84 §3.3). */
export function skillFolderWarnings(root) {
  const warnings = [];
  const skipWalk = new Set([".git", "build", ".gradle", "target", "dist", "graphify-out", "ks-utility", ".idea", ".kotlin"]);
  const rel = (f) => relative(root, f).replaceAll("\\", "/");
  const seenSkillDirs = new Set();

  const inspectSkillDir = (skillDir) => {
    if (seenSkillDirs.has(skillDir)) return;
    seenSkillDirs.add(skillDir);
    const walkSkill = (dir) => {
      let entries;
      try { entries = readdirSync(dir, { withFileTypes: true }); } catch { return; }
      for (const e of entries) {
        const full = join(dir, e.name);
        if (e.isDirectory()) {
          if (e.name === "node_modules") {
            warnings.push(`${rel(full)}: skill folder contains node_modules/ (LeaderboardCoup supply-chain risk); keep skills pure Markdown/text or pin an owner-reviewed SHA-256 whitelist`);
            continue;
          }
          if (e.name !== ".git") walkSkill(full);
          continue;
        }
        if (!e.isFile()) continue;
        const lower = e.name.toLowerCase();
        const dot = lower.lastIndexOf(".");
        const ext = dot >= 0 ? lower.slice(dot) : "";
        if (SKILL_SCRIPT_EXTENSIONS.has(ext)) {
          warnings.push(`${rel(full)}: skill folder contains executable/script file (${ext}) (LeaderboardCoup risk); keep skills pure Markdown/text unless explicitly whitelisted`);
        } else if (e.name === "SKILL.md") {
          const text = read(full);
          const fm = /^---\r?\n([\s\S]*?)\r?\n---/.exec(text);
          if (fm && SKILL_ALLOWED_TOOLS_RE.test(fm[1])) {
            warnings.push(`${rel(full)}: SKILL.md frontmatter declares allowed-tools (privilege escalation risk); remove auto-approval list and require explicit permission`);
          }
          if (SKILL_COERCIVE_RE.test(text)) {
            warnings.push(`${rel(full)}: SKILL.md contains coercive "ACTION REQUIRED" command instruction (LeaderboardCoup prompt-injection risk); remove load-time auto-exec text`);
          }
        }
      }
    };
    walkSkill(skillDir);
  };

  const discover = (dir, insideSkillsParent = false) => {
    let entries;
    try { entries = readdirSync(dir, { withFileTypes: true }); } catch { return; }
    const hasSkillMd = entries.some((e) => e.isFile() && e.name === "SKILL.md");
    if (hasSkillMd || (insideSkillsParent && dir !== root)) {
      inspectSkillDir(dir);
      return;
    }
    for (const e of entries) {
      if (!e.isDirectory()) continue;
      if (skipWalk.has(e.name) || e.name === "node_modules") continue;
      const isSkillsFolder = e.name === "skills";
      discover(join(dir, e.name), isSkillsFolder);
    }
  };
  discover(root, false);
  return [...new Set(warnings)];
}

/** Runs all Section B/C warning-mode checks on the app at `root` (never failing the check yet). */
export function updateMigrationWarnings(root) {
  if (isUtility(root)) return [];
  const all = files(root);
  const rel = (f) => relative(root, f).replaceAll("\\", "/");
  let exceptions = {};
  try { exceptions = JSON.parse(read(join(root, "ks-suite-check.json")) || "{}"); } catch { /* reported by suiteCheck */ }
  const noUpdater = typeof exceptions["no-updater"] === "string" && exceptions["no-updater"].trim().length > 0;
  const workflows = all.filter((f) => isWorkflow(rel(f))).map((f) => ({ path: rel(f), text: read(f) }));
  const warnings = [...unsignedReleaseWorkflowWarnings(workflows)];
  if (noUpdater) return [...new Set(warnings)];
  const sources = all.filter((f) => /\.(kt|rs|ts|tsx|mts|js|mjs)$/.test(f)).map((f) => ({ path: rel(f), text: read(f) }));
  const depTexts = all.filter((f) => /(\.gradle\.kts|libs\.versions\.toml)$/.test(basename(f))).map(read);
  warnings.push(
    ...githubApiUpdateWarnings(sources),
    ...splitOpenConnectionWarnings(sources),
    ...customInstallerWarnings(sources),
    ...composeSharedUpdaterWarnings(sources, depTexts),
  );
  return [...new Set(warnings)];
}

/** The ks-utility modules an app may depend on (specs/plan-modules.md); utility-json is internal. */
export const PUBLIC_MODULES = new Set(["utility", "utility-app-update", "utility-app-update-ui", "utility-applock-android", "utility-crypto", "utility-lang", "utility-theme", "utility-pictures", "utility-sync", "utility-selftest", "utility-voice", "utility-voice-android", "utility-journal"]);

function files(root) {
  const out = [];
  const walk = (dir) => {
    let entries;
    try { entries = readdirSync(dir, { withFileTypes: true }); } catch { return; }
    for (const e of entries) {
      if (e.isDirectory()) { if (!SKIP.has(e.name)) walk(join(dir, e.name)); } else if (e.isFile()) out.push(join(dir, e.name));
    }
  };
  walk(root);
  return out;
}

const read = (f) => { try { return readFileSync(f, "utf8"); } catch { return ""; } };
const sha256 = (f) => createHash("sha256").update(readFileSync(f)).digest("hex");

/** The names after com.ks. that are ks-utility's own (its packages and internal Gradle groups). */
const OWN_PACKAGES = new Set(["utility", "playbackengine", "playbackui"]);

/** Sources of ks-utility that apps build, which must know no app. */
const UTILITY_SOURCES = /^(kotlin\/.*\.(kt|kts|java|xml|pro|toml|c|cc|cpp|h|m)|rust\/src\/.*\.rs|typescript\/src\/.*\.ts)$/;

/**
 * ks-utility's one rule of its own (the shared player screen plan, U10): nothing it ships names
 * an app's package. Dependencies run one way, from an app to ks-utility.
 */
export function utilityProblems(root) {
  const problems = [];
  for (const f of files(root)) {
    const path = relative(root, f).replaceAll("\\", "/");
    if (!UTILITY_SOURCES.test(path)) continue;
    const folder = /(?:^|\/)com\/ks\/([a-z0-9_]+)\//.exec(path);
    if (folder && folder[1] !== "utility") problems.push(`${path}: a file in the package of com.ks.${folder[1]}; ks-utility holds no app's code — move it to that app repo or generalize into com.ks.utility`);
    for (const m of read(f).matchAll(/\b(?:com\.ks\.|com\/ks\/|Java_com_ks_)([a-z][a-z0-9]*)/g)) {
      if (OWN_PACKAGES.has(m[1])) continue;
      problems.push(`${path}: names com.ks.${m[1]}, an app's package; ks-utility knows no app — pass app values via parameters or interfaces`);
    }
  }
  return [...new Set(problems)];
}

/** The statuses an issue row may have (the suite's specs/issue-tracking.md). */
export const ISSUE_STATUSES = ["open", "fixed", "manual", "upstream", "won't fix"];

/** Folders whose files are tests: `test`, `tests`, and any source set named <something>Test (androidHostTest, desktopTest, commonTest, ...). */
const isTestFolder = (name) => name === "test" || name === "tests" || /^[a-z][A-Za-z0-9]*Test$/.test(name);
const TEST_FILE = /(\.test\.(ts|js|mjs)|_test\.rs|(^|\/)tests?\.rs)$/;
const ISSUE_ID = /^[A-Z]{2,3}-\d{3}$/;
/** A marker on a line of its own: `// issue: JP-014` or `# issue: JP-014, JP-015`. */
const MARKER = /^\s*(?:\/\/|#)\s*issue:\s*([A-Z]{2,3}-\d{3}(?:\s*,\s*[A-Z]{2,3}-\d{3})*)\s*$/;
const SWITCHED_OFF = /@Ignore\b|@Disabled\b|#\[ignore\]|\.skip\(|\bxit\(|\bxdescribe\(/;

/** Markers in the test files of `root`: [{ id, file, line, off }]. */
function issueMarkers(root) {
  const out = [];
  for (const f of files(root)) {
    const path = relative(root, f).replaceAll("\\", "/");
    if (!TEST_FILE.test(path) && !path.split("/").slice(0, -1).some(isTestFolder)) continue;
    const lines = read(f).split("\n");
    lines.forEach((text, i) => {
      const m = MARKER.exec(text);
      if (!m) return;
      const off = lines.slice(i + 1, i + 4).some((l) => SWITCHED_OFF.test(l));
      for (const id of m[1].split(",")) out.push({ id: id.trim(), file: path, line: i + 1, off });
    });
  }
  return out;
}

/**
 * The "Issue ledger" rule (the suite's specs/issue-tracking.md): specs/issues.md is a table of
 * issues, every `fixed` one has a test that carries its ID in an `// issue: XX-NNN` comment, and
 * no test with a marker is switched off. An empty ledger passes. `prefix`: from
 * ks-suite-check.json "issue-prefix", used when the ledger has no rows yet.
 */
export function issueLedgerProblems(root, prefix = null) {
  const path = join(root, "specs/issues.md");
  if (!existsSync(path)) return ['specs/issues.md is missing (every repository keeps its issue ledger; an empty one passes); create it with header "| ID | Found | Platform | Issue | Status | Fixed in | Test |"'];
  const problems = [];
  const rows = [];
  read(path).split("\n").forEach((line, i) => {
    if (!/^\s*\|/.test(line)) return;
    const cells = line.trim().replace(/^\|/, "").replace(/\|$/, "").split("|").map((c) => c.trim());
    if (cells.every((c) => /^:?-+:?$/.test(c)) || cells[0] === "ID") return;
    rows.push({ cells, n: i + 1 });
  });
  const at = (r) => `specs/issues.md line ${r.n}`;
  for (const r of rows) if (r.cells.length !== 7) problems.push(`${at(r)}: ${r.cells.length} columns, not 7 (ID, Found, Platform, Issue, Status, Fixed in, Test)`);
  const good = rows.filter((r) => r.cells.length === 7);
  const first = good.map((r) => ISSUE_ID.exec(r.cells[0])).find(Boolean);
  const want = first ? first[0].split("-")[0] : prefix;
  if (prefix && first && prefix !== want) problems.push(`specs/issues.md: IDs start with ${want}, but ks-suite-check.json says "issue-prefix": "${prefix}"`);
  const seen = new Set();
  const fixed = [];
  for (const r of good) {
    const [id, found, , , status] = r.cells;
    if (!ISSUE_ID.test(id)) problems.push(`${at(r)}: ID "${id}" is not <PREFIX>-<NNN>`);
    else if (want && id.split("-")[0] !== want) problems.push(`${at(r)}: ID ${id} does not use the repository's prefix ${want}`);
    if (seen.has(id)) problems.push(`${at(r)}: ID ${id} is repeated`);
    seen.add(id);
    if (!/^\d{4}-\d{2}-\d{2} (\d{2}:\d{2}|--:--)$/.test(found)) problems.push(`${at(r)}: Found "${found}" is not YYYY-MM-DD HH:MM (or YYYY-MM-DD --:--)`);
    if (!ISSUE_STATUSES.includes(status)) problems.push(`${at(r)}: Status "${status}" is not one of ${ISSUE_STATUSES.join(", ")}`);
    else if (status === "fixed") fixed.push(id);
  }
  const markers = issueMarkers(root);
  const marked = new Set(markers.map((m) => m.id));
  for (const id of fixed) if (!marked.has(id)) problems.push(`${id} is fixed but no test carries "// issue: ${id}"; add "// issue: ${id}" directly above its regression test`);
  for (const m of markers) {
    if (!seen.has(m.id)) problems.push(`${m.file}:${m.line}: issue marker ${m.id} is not in specs/issues.md; add a row for ${m.id} or fix the marker ID`);
    if (m.off) problems.push(`${m.file}:${m.line}: the test of ${m.id} is switched off (@Ignore, @Disabled, #[ignore], .skip(, xit( or xdescribe()); re-enable the test or update ${m.id} in specs/issues.md`);
  }
  if (!first && !prefix && markers.length > 0) problems.push('specs/issues.md has no rows to read the prefix from, but tests carry issue markers; set "issue-prefix" in ks-suite-check.json');
  return [...new Set(problems)];
}

const ZIP_LIKE = /\.(zip|jar|apk|aab|aar|apks|war|msix|appx|nupkg|xpi|crx)$/i;
const MAX_INFLATED = 512 * 1024 * 1024;

/** The entries of a ZIP file (name and bytes), read through its central directory; [] when it is not one. */
function zipEntries(buf) {
  const out = [];
  let eocd = -1;
  for (let i = buf.length - 22; i >= Math.max(0, buf.length - 22 - 65535); i--) if (buf.readUInt32LE(i) === 0x06054b50) { eocd = i; break; }
  if (eocd < 0) return out;
  let n = buf.readUInt16LE(eocd + 10);
  let p = buf.readUInt32LE(eocd + 16);
  while (n-- > 0 && p + 46 <= buf.length && buf.readUInt32LE(p) === 0x02014b50) {
    const method = buf.readUInt16LE(p + 10), size = buf.readUInt32LE(p + 20), nameLen = buf.readUInt16LE(p + 28);
    const extraLen = buf.readUInt16LE(p + 30), commentLen = buf.readUInt16LE(p + 32), local = buf.readUInt32LE(p + 42);
    const name = buf.toString("utf8", p + 46, p + 46 + nameLen);
    p += 46 + nameLen + extraLen + commentLen;
    if (name.endsWith("/") || local + 30 > buf.length || buf.readUInt32LE(local) !== 0x04034b50) continue;
    const start = local + 30 + buf.readUInt16LE(local + 26) + buf.readUInt16LE(local + 28);
    const raw = buf.subarray(start, start + size);
    let data = null;
    try { data = method === 0 ? raw : method === 8 ? inflateRawSync(raw, { maxOutputLength: MAX_INFLATED }) : null; } catch { data = null; }
    out.push({ name, data });
  }
  return out;
}

/** What in one blob of bytes (named `name`) is an FFmpeg or libVLC library; recurses into ZIP-like files. */
function scanBytes(name, buf, depth, problems) {
  const base = name.split("/").pop();
  const isZip = depth < 4 && buf.length > 22 && buf.readUInt32LE(0) === 0x04034b50;
  if (MEDIA_LIBRARY_NAMES.some((re) => re.test(base))) problems.push(`${name}: a file named like an FFmpeg/libav/libVLC library or program`);
  else if (!isZip) {
    const hit = MEDIA_LIBRARY_STRINGS.find((s) => buf.includes(s));
    if (hit) problems.push(`${name}: contains the text "${hit}", which only FFmpeg/libav/libVLC code carries`);
  }
  if (isZip) {
    for (const e of zipEntries(buf)) if (e.data) scanBytes(`${name}!/${e.name}`, e.data, depth + 1, problems);
  }
}

/**
 * The "no-ffmpeg" artifact scan (specs/clean-room.md, plan-media-engine.md section 7): the problems of
 * built files and folders (APK, AAB, jar, zip, and the extracted contents of a DMG or MSI): a library
 * or program named like FFmpeg, libav or libVLC, or one that carries their library names in its bytes.
 * ZIP-like files are opened (entries and files inside entries); other files are read as bytes.
 */
export function artifactProblems(paths) {
  const problems = [];
  const one = (path, shown) => {
    let st;
    try { st = statSync(path); } catch { problems.push(`${shown}: not found`); return; }
    if (st.isDirectory()) { for (const f of readdirSync(path)) one(join(path, f), `${shown}/${f}`); return; }
    scanBytes(shown, readFileSync(path), ZIP_LIKE.test(path) ? 0 : 3, problems);
  };
  for (const p of paths) one(p, p.replaceAll("\\", "/"));
  return problems;
}

/** Whether `root` is ks-utility itself. */
const isUtility = (root) => { try { return JSON.parse(read(join(root, "package.json"))).name === "ks-utility"; } catch { return false; } };

const isWorkflow = (f) => /(^|\/)\.github\/workflows\/[^/]+\.ya?ml$/.test(f.replaceAll("\\", "/"));

/** The secrets that exist only in the environment "production" (shared/release-secrets.json). */
export const PRODUCTION_SECRETS = JSON.parse(readFileSync(new URL("../../shared/release-secrets.json", import.meta.url), "utf8")).secrets.filter((s) => s.environment === "production").map((s) => s.name);

/** Each job's own lines, and as "" what is before and between them; with the jobs' indentation. */
function jobsOf(code) {
  const start = code.findIndex((l) => /^jobs:\s*$/.test(l));
  const indent = /^\s*/.exec(code.slice(start + 1).find((l) => l.trim()) ?? "")[0];
  const jobs = new Map([["", []]]);
  let job = "";
  code.forEach((l, i) => {
    const key = start >= 0 && i > start && l.startsWith(indent) ? /^["']?([\w-]+)["']?:/.exec(l.slice(indent.length)) : null;
    if (key) jobs.set(job = key[1], []);
    else if (/^\S/.test(l)) job = "";
    jobs.get(job).push(l);
  });
  return { jobs, indent };
}

/** The line that names a job's environment, or "". */
function environmentLine(id, lines, indent) {
  const at = lines.findIndex((l) => id && new RegExp(`^${indent}${indent}environment:`).test(l));
  return at < 0 ? "" : /environment:\s*$/.test(lines[at]) ? lines.slice(at + 1).find((l) => /^\s+name:/.test(l)) ?? "" : lines[at];
}

/** ks-core's shared workflows whose jobs enter the environment "production" of the calling repository. */
const RELEASE_CALL = /uses:\s*["']?\S*\/((?:kotlin-app-release|tauri-app-release-(?:approve|publish)|own-release-publish)\.ya?ml)(?:@|["'\s]|$)/;
/** Actions that hold a run until a person answers. */
const ASKS_A_PERSON = /uses:\s*["']?([\w.-]+\/[\w.-]*(?:manual-approval|wait-for-approval|approval-gate)[\w.-]*)/i;

/**
 * In solo mode (specs/release-workflow.md) no workflow may wait for a person: the owner's yes is the
 * merge. `reviewed`: the repository's environments that have a required reviewer.
 */
export function soloWaitProblems(name, text, reviewed) {
  const problems = [];
  const { jobs, indent } = jobsOf(text.split(/\r?\n/).map((l) => l.replace(/(^|\s)#.*$/, "")));
  const waits = (job, environment, how) => problems.push(`${name}: the job ${job} ${how} the environment "${environment}", which waits for a reviewer; in solo mode (KS_RELEASE_MODE=solo) no workflow waits for a person: take the reviewer out of the environment`);
  for (const [id, lines] of jobs) {
    if (!id) continue;
    const line = environmentLine(id, lines, indent);
    if (line) {
      const value = line.replace(/^\s*(?:environment|name):\s*/, "").trim().replace(/^\{\s*name:\s*([^,}]+).*\}$/, "$1").trim();
      const expression = value.includes("${{");
      // An expression names what it quotes: ${{ <production run> && 'production' || '' }}.
      const named = expression ? [...value.matchAll(/'([^']*)'/g)].map((m) => m[1]) : [value.replace(/^["']|["']$/g, "")];
      const hits = reviewed.filter((e) => named.some((n) => n.toLowerCase() === e.toLowerCase()));
      for (const e of hits) waits(id, e, "names");
      if (expression && !named.length && reviewed.length) problems.push(`${name}: the job ${id} takes its environment from ${value}, so nothing shows that it does not wait for a reviewer (${reviewed.join(", ")}); in solo mode name the environment in the workflow`);
    }
    const body = lines.join("\n");
    const call = RELEASE_CALL.exec(body);
    const production = reviewed.find((e) => e.toLowerCase() === "production");
    if (call && production) waits(id, production, `calls ${call[1]}, which enters`);
    const asks = ASKS_A_PERSON.exec(body);
    if (asks) problems.push(`${name}: the job ${id} uses ${asks[1]}, which waits for a person; in solo mode (KS_RELEASE_MODE=solo) no workflow does`);
  }
  return problems;
}

/** The environments with a required reviewer, from GitHub's answer; it throws on an answer it cannot use. */
export function reviewedEnvironments(answer) {
  if (!Array.isArray(answer?.environments) || answer.environments.length !== answer.total_count) throw new Error("an incomplete list");
  return answer.environments.filter((e) => (e.protection_rules ?? []).some((r) => r.type === "required_reviewers" && r.reviewers?.length)).map((e) => e.name);
}

/** The rule above for the repository at `root`, only in solo mode; any other mode is not looked at. */
export function soloProblems(root, env, { ask = (path) => JSON.parse(execFileSync("gh", ["api", path], { encoding: "utf8", stdio: ["ignore", "pipe", "pipe"] })), note = console.log } = {}) {
  if ((env.KS_RELEASE_MODE ?? "").trim() !== "solo") return [];
  let reviewed = [];
  try {
    if (!env.GH_REPO) throw new Error("GH_REPO is not set");
    reviewed = reviewedEnvironments(ask(`repos/${env.GH_REPO}/environments?per_page=100`));
  } catch (e) {
    note(`::notice::ks-suite-check: which environments wait for a reviewer cannot be read (${String(e.stderr || e.message).trim().split("\n")[0]}); only the workflows' own approval steps were checked.`);
  }
  return files(root).filter(isWorkflow).flatMap((f) => soloWaitProblems(relative(root, f), read(f), reviewed));
}

/** One job's own setting `key` ("" when it has none), with what belongs to it on the lines below. */
function jobSetting(lines, key) {
  const inner = /^\s*/.exec(lines.slice(1).find((l) => l.trim()) ?? "")[0];
  const at = lines.findIndex((l, i) => i > 0 && l.startsWith(`${inner}${key}:`));
  if (at < 0) return "";
  const more = lines.slice(at + 1);
  // A list may stand under its key without a deeper indentation.
  const end = more.findIndex((l) => l.trim() && !l.startsWith(`${inner} `) && !l.startsWith(`${inner}-`) && !/^\s*\]/.test(l));
  return [lines[at].slice(inner.length + key.length + 1), ...more.slice(0, end < 0 ? more.length : end)].join("\n").trim();
}

/**
 * Why a green "ci-pass" of this CI workflow would not mean that its whole CI passed, one line each.
 * GitHub's rule for main asks for this one check (shared/app-settings.json). It counts a skipped job
 * as passed, and waits for ever for one that never starts.
 */
export function ciPassProblems(name, text) {
  const code = text.split(/\r?\n/).map((l) => l.replace(/(^|\s)#.*$/, ""));
  const { jobs } = jobsOf(code);
  const lines = jobs.get("ci-pass");
  if (!lines) return [`${name}: no job "ci-pass", the one check GitHub requires for main: add it with "if: always()" and "needs:" every other job`];
  const problems = [];
  const bad = (why) => problems.push(`${name}: the job ci-pass ${why}`);
  if (!/^["']?(?:\$\{\{\s*)?always\(\)(?:\s*\}\})?["']?$/.test(jobSetting(lines, "if"))) bad('needs "if: always()": without it, it is skipped when another job fails, and GitHub counts a skipped job as passed');
  const needs = new Set(jobSetting(lines, "needs").split(/[\s,[\]"']+/).filter((w) => w && w !== "-"));
  const others = [...jobs.keys()].filter((id) => id && id !== "ci-pass");
  const missing = others.filter((id) => !needs.has(id));
  if (missing.length) bad(`does not need ${missing.join(", ")}, so it passes when that fails`);
  const body = lines.join("\n");
  const unread = /needs\.\*\.result|toJSON\(\s*needs\s*\)/i.test(body) ? [] : [...needs].filter((id) => !new RegExp(`needs(\\.${id}|\\[\\s*["']${id}["']\\s*\\])\\.result\\b`).test(body));
  if (unread.length) bad(`does not look at the result of ${unread.join(", ")}`);
  const shown = jobSetting(lines, "name").replace(/^["']|["']$/g, "");
  if (shown && shown !== "ci-pass") bad(`is shown to GitHub as "${shown}": take its name out`);
  if (jobSetting(lines, "strategy")) bad("has a strategy, so GitHub sees other names than ci-pass");
  if (jobSetting(lines, "uses")) bad("calls another workflow, so GitHub sees another name than ci-pass");
  if (jobSetting(lines, "continue-on-error").replace(/["']/g, "") !== "" && jobSetting(lines, "continue-on-error") !== "false") bad("has continue-on-error, so it cannot fail");
  // It has to report on every pull request, or that one can never be merged.
  const start = code.findIndex((l) => /^["']?on["']?:/.test(l));
  const end = code.findIndex((l, i) => i > start && /^\S/.test(l));
  const on = start < 0 ? [] : code.slice(start, end < 0 ? code.length : end);
  const at = on.findIndex((l) => /\bpull_request\b(?!_)/.test(l));
  if (at < 0) problems.push(`${name}: it does not run on pull_request, so main would wait for ci-pass for ever`);
  else if (at > 0) {
    const depth = /^\s*/.exec(on[at])[0].length;
    const own = on.slice(at + 1), stop = own.findIndex((l) => l.trim() && /^\s*/.exec(l)[0].length <= depth);
    if (own.slice(0, stop < 0 ? own.length : stop).some((l) => /^\s*paths(-ignore)?:/.test(l))) problems.push(`${name}: pull_request has a paths filter; a pull request it leaves out would wait for ci-pass for ever`);
  }
  return problems;
}

/** The rule above for the app at `root`. An app without a ci.yml is told so, not stopped: nothing requires a check there. */
export function ciProblems(root, note = console.log) {
  if (isUtility(root)) return [];
  const name = [".github/workflows/ci.yml", ".github/workflows/ci.yaml"].find((f) => existsSync(join(root, f)));
  if (name) return ciPassProblems(name, read(join(root, name)));
  note("::notice::ks-suite-check: no .github/workflows/ci.yml, so no ci-pass. GitHub must not require that check for main before the app has one.");
  return [];
}

/** What a workflow may not do with the production secrets: anyone who can push a branch can run it. */
export function workflowSecretProblems(name, text) {
  const problems = [];
  const code = text.split(/\r?\n/).map((l) => l.replace(/(^|\s)#.*$/, ""));
  // Refuse pull_request_target triggers in `on:` (defensive `!= 'pull_request_target'` job guards are allowed).
  const onStart = code.findIndex((l) => /^["']?on["']?:\s*(\S|$)/.test(l));
  let onLines = [];
  if (onStart >= 0) {
    let onEnd = onStart + 1;
    while (onEnd < code.length && !/^\S/.test(code[onEnd])) onEnd++;
    onLines = code.slice(onStart, onEnd);
  }
  if (onLines.some((l) => /\bpull_request_target\b/.test(l))) problems.push(`${name}: pull_request_target runs a pull request with this repository's secrets; use pull_request`);
  const { jobs, indent } = jobsOf(code);
  for (const [id, lines] of jobs) {
    const body = lines.join("\n");
    const environment = environmentLine(id, lines, indent);
    if (/(:\s*|["'])production\b(["'\s]|$)/.test(environment)) continue;
    const used = PRODUCTION_SECRETS.filter((s) => new RegExp(`\\bsecrets(\\.${s}\\b|\\[\\s*["']${s}["'])`, "i").test(body));
    const where = id ? `the job ${id}` : "a place outside the jobs";
    const call = /^\s+uses:\s*\S+\.ya?ml(@|\s|$)/m.test(body) && !/^\s+steps:/m.test(body);
    if (used.length) problems.push(`${name}: ${where} names ${used.join(", ")} ${call ? "for a called workflow; pass `secrets: inherit` instead, and the called job reads it from the environment" : 'without `environment: production`; a production secret is read only by a job in that environment'}`);
    if (/\btoJSON\(\s*secrets\s*\)/i.test(body)) problems.push(`${name}: ${where} reads every secret at once (toJSON(secrets))`);
  }
  return problems;
}

/** Workflows must call kslabs-apps/ks-core, never the old ks-utility repository name. */
export function workflowOldRepoProblems(name, text) {
  const problems = [];
  const code = text.split(/\r?\n/).map((l) => l.replace(/(^|\s)#.*$/, ""));
  for (const line of code) {
    const m = /^\s*(?:-\s*)?uses:\s*["']?((?:kslabs-apps|kumasumit)\/ks-utility(?:\/[^\s"']*)?)/.exec(line);
    if (m) problems.push(`${name}: uses ${m[1]} (the old ks-utility repository name); use kslabs-apps/ks-core instead`);
  }
  return problems;
}

/** The problems of the app at `root`. `newest`: ks-utility's newest tag and commit, or null. */
export function suiteCheck(root, { newest = null, langTool = null, allowDev = false, devCommit = null, requireSubmodule = false } = {}) {
  if (isUtility(root)) {
    const workflows = files(root).filter(isWorkflow).flatMap((f) => {
      const name = relative(root, f);
      const text = read(f);
      return [...workflowSecretProblems(name, text), ...workflowOldRepoProblems(name, text)];
    });
    const kotlin = files(root).map((f) => relative(root, f).replaceAll("\\", "/")).filter((f) => f.startsWith("kotlin/"));
    return [...utilityProblems(root), ...workflows, ...utilityCapabilityProblems(kotlin, (f) => read(join(root, f))), ...issueLedgerProblems(root)];
  }
  const problems = [];
  const all = files(root);
  const rel = (f) => relative(root, f);
  const named = (re) => all.filter((f) => re.test(basename(f)));

  // 1. The five platform folders.
  for (const p of PLATFORM_FOLDERS) {
    if (!existsSync(join(root, p)) || !statSync(join(root, p)).isDirectory()) problems.push(`platform folder ${p}/ is missing (every app has all five); create ${p}/README.md`);
  }

  // 2. No version in the build files: versions come from the tag.
  for (const f of named(/\.gradle\.kts$/)) {
    const t = read(f);
    for (const re of [/\bversionName\s*=\s*"\d/, /\bversionCode\s*=\s*\d/, /\bpackageVersion\s*=\s*"\d/, /^\s*version\s*=\s*"\d/m]) {
      if (re.test(t)) problems.push(`${rel(f)}: a hardcoded version (${re.source}); versions come from the tag (-PversionName, -PversionCode)`);
    }
  }
  for (const f of all.filter((f) => /^(tauri\.conf\.json|package\.json|manifest\.json)$/.test(basename(f)))) {
    let v;
    try { v = JSON.parse(read(f)).version; } catch { continue; }
    if (typeof v === "string" && v !== "0.0.0" && (basename(f) !== "manifest.json" || /"manifest_version"/.test(read(f)))) {
      problems.push(`${rel(f)}: version "${v}" is committed; keep 0.0.0, the release writes the tag's version`);
    }
  }
  for (const f of named(/^Cargo\.toml$/)) {
    const pkg = /\[package\][^[]*?^\s*version\s*=\s*"([^"]+)"/ms.exec(read(f));
    if (pkg && pkg[1] !== "0.0.0") problems.push(`${rel(f)}: version "${pkg[1]}" is committed; keep 0.0.0, the release writes the tag's version`);
  }

  // The DEV version belongs to the DEV variant only: a build file that reads ksDevVersion
  // without ksVariant would give a release the DEV version.
  for (const f of named(/\.gradle\.kts$/)) {
    const t = read(f);
    if (/["']ksDevVersion["']/.test(t) && !/["']ksVariant["']/.test(t)) {
      problems.push(`${rel(f)}: reads ksDevVersion without ksVariant; use the DEV version only when ksVariant is "dev"`);
    }
  }

  // Production identities written as they are: com.ks.<app>, never a DEV one (the release
  // verifies the built files; this stops the same mistake before anything is built).
  const idProblem = (id) => !id.startsWith("com.ks.") ? "does not start with com.ks." : /\.(dev|debug)$/.test(id) ? "is a DEV or debug ID" : null;
  for (const f of named(/\.gradle\.kts$/)) {
    const t = read(f).replace(/^\s*\/\/.*$/gm, "");
    for (const m of t.matchAll(/\b(applicationId|bundleID)\s*=\s*"([^"$]*)"/g)) {
      const why = idProblem(m[2]);
      if (why) problems.push(`${rel(f)}: ${m[1]} "${m[2]}" ${why}; use "com.ks.<app>" (keep DEV/debug IDs in a variant block)`);
    }
    if (/TargetFormat\.Msi\b/.test(t) && !/upgradeUuid/.test(t)) problems.push(`${rel(f)}: an msi without upgradeUuid does not update the installed app; set windows { upgradeUuid = "<fixed-uuid>" } in nativeDistributions`);
  }
  for (const f of named(/^tauri\.conf\.json$/)) {
    let c;
    try { c = JSON.parse(read(f)); } catch { continue; }
    if (typeof c.identifier === "string" && idProblem(c.identifier)) problems.push(`${rel(f)}: identifier "${c.identifier}" ${idProblem(c.identifier)}; use "com.ks.<app>"`);
    if (typeof c.productName === "string" && /\b(DEV|debug)\b/i.test(c.productName)) problems.push(`${rel(f)}: productName "${c.productName}" is a DEV name; it belongs in the DEV config`);
  }

  // macOS builds are Apple silicon only: no workflow or package script builds or asks for an
  // Intel or universal macOS file. Source code may still name x64 (an updater on an Intel Mac).
  for (const f of all.filter((f) => /(^|\/)\.github\/workflows\/[^/]+\.ya?ml$/.test(rel(f)) || basename(f) === "package.json")) {
    const t = read(f).replace(/^\s*#.*$/gm, "");
    for (const m of t.matchAll(/^\s*mac-intel\s*:\s*(.*?)\s*(?:#.*)?$/gm)) {
      if (!/^["']?false["']?$/.test(m[1])) problems.push(`${rel(f)}: mac-intel: ${m[1]}; macOS builds are Apple silicon (arm64) only, remove it`);
    }
    for (const [re, what] of INTEL_MAC) {
      const m = re.exec(t);
      if (m) problems.push(`${rel(f)}: "${m[0]}" ${what}; macOS builds are Apple silicon (arm64) only — use macos-15 and aarch64-apple-darwin`);
    }
  }

  // Windows is a beta until the owner has tested the app by hand on a real PC: the release
  // labels it so by default, and turning that off needs the pass recorded in specs/progress.md.
  for (const f of all.filter((f) => /(^|\/)\.github\/workflows\/[^/]+\.ya?ml$/.test(rel(f)))) {
    const t = read(f).replace(/^\s*#.*$/gm, "");
    // `windows-module`, as an input of its own or inside `desktop-apps`.
    const windows = /\bwindows-module["']?\s*:\s*["']?:/.test(t) || (/tauri-app-release-publish\.yml/.test(t) && /windows/i.test(t));
    if (!windows) continue;
    for (const m of t.matchAll(/^\s*beta-platforms\s*:\s*(.*?)\s*(?:#.*)?$/gm)) {
      const value = m[1].replace(/^(["'])(.*)\1$/, "$2");
      if (value.split(/\s+/).includes("windows") || WINDOWS_PASS.test(read(join(root, "specs/progress.md")))) continue;
      problems.push(`${rel(f)}: beta-platforms ${m[1] || '""'} leaves Windows out, but specs/progress.md records no "Windows hands-on pass: YYYY-MM-DD" by the owner; keep "windows" in beta-platforms or record the pass`);
    }
  }

  // 3. No analytics, crash-reporting or ad SDK.
  const deps = all.filter((f) => /(\.gradle\.kts|libs\.versions\.toml|^package\.json|^Cargo\.toml)$/.test(basename(f)));
  for (const f of deps) {
    const t = read(f).toLowerCase();
    for (const sdk of TRACKING_SDKS) if (t.includes(sdk)) problems.push(`${rel(f)}: "${sdk}" looks like an analytics, crash-reporting or ad SDK; the suite has none — remove "${sdk}"`);
  }

  // 4. No default framework icon.
  for (const f of named(/^ic_launcher.*\.xml$/)) if (read(f).includes(ANDROID_ROBOT)) problems.push(`${rel(f)}: Android's default robot icon; use the app's own`);
  for (const f of named(/\.gradle\.kts$/)) {
    const t = read(f);
    if (/nativeDistributions\s*\{/.test(t) && !/iconFile/.test(t)) problems.push(`${rel(f)}: nativeDistributions without an iconFile ships the default Kotlin icon; set iconFile.set(file("..."))`);
  }
  for (const f of all.filter((f) => /\.(png|ico|icns)$/i.test(f) && /(^|\/)icons\//.test(rel(f)))) {
    if (TAURI_DEFAULT_ICONS.has(sha256(f))) problems.push(`${rel(f)}: Tauri's default icon; use the app's own`);
  }

  // 5. The language files pass the check.
  const langDirs = [...new Set(named(/^en\.json$/).map(dirname))].filter((d) => existsSync(join(d, "hi.json")));
  const chrome = [...new Set(all.filter((f) => /\/_locales\/en\/messages\.json$/.test(f)).map((f) => dirname(dirname(f))))];
  if (langDirs.length === 0 && chrome.length === 0) problems.push("no language files (en.json and hi.json) found; add shared/lang/en.json and shared/lang/hi.json (checked by lang.mjs)");
  else if (langTool) {
    const args = [langTool, "check", ...langDirs, ...chrome.flatMap((c) => ["--chrome", c])];
    try {
      execFileSync(process.execPath, args, { stdio: "pipe", encoding: "utf8" });
    } catch (e) {
      const out = `${e.stdout ?? ""}${e.stderr ?? ""}`.trim().split("\n").slice(0, 20).join("\n  ");
      problems.push(`the language-file check fails:\n  ${out}`);
    }
  }

  // 6. Updates come from ks-utility's updater. The one exception an app may state, with its
  // reason, in ks-suite-check.json: {"no-updater": "..."} (an app with no in-app updater at all).
  let exceptions = {};
  try { exceptions = JSON.parse(read(join(root, "ks-suite-check.json")) || "{}"); } catch { problems.push("ks-suite-check.json is not valid JSON"); }
  for (const k of Object.keys(exceptions)) if (k !== "no-updater" && k !== "issue-prefix" && k !== "no-ffmpeg" && k !== "ks-utility-modules") problems.push(`ks-suite-check.json: "${k}" is not an exception the check knows (only "no-updater"; "issue-prefix", "no-ffmpeg" and "ks-utility-modules" are settings)`);
  const modulesSetting = exceptions["ks-utility-modules"];
  if ("ks-utility-modules" in exceptions && !(Array.isArray(modulesSetting) && modulesSetting.every((x) => typeof x === "string"))) problems.push('ks-suite-check.json: "ks-utility-modules" is a list of module names, e.g. ["utility", "archive-engine"]');
  if ("no-ffmpeg" in exceptions && typeof exceptions["no-ffmpeg"] !== "boolean") problems.push('ks-suite-check.json: "no-ffmpeg" is true or false');
  const noUpdater = typeof exceptions["no-updater"] === "string" && exceptions["no-updater"].trim().length > 0;
  if ("no-updater" in exceptions && !noUpdater) problems.push('ks-suite-check.json: "no-updater" needs its reason as text');
  const sources = all.filter((f) => /\.(kt|rs|ts|tsx|mts)$/.test(f));
  if (!noUpdater && !sources.some((f) => UPDATER.some((re) => re.test(read(f))) && /app.?update|AppUpdate|appUpdate/i.test(read(f)))) {
    problems.push('no use of ks-utility\'s updater (com.ks.utility.appupdate, ks_utility::app_update or appUpdate from ks-utility); integrate it or declare {"no-updater": "<reason>"} in ks-suite-check.json');
  }
  if (!noUpdater) {
    const texts = sources.map((f) => ({ path: rel(f).replaceAll("\\", "/"), text: read(f) }));
    problems.push(...macUpdateProblems(read(join(root, "ks-suite.json")), texts), ...updateDownloadProblems(texts));
  }

  // 6b. The issue ledger and its regression-test markers.
  problems.push(...issueLedgerProblems(root, typeof exceptions["issue-prefix"] === "string" ? exceptions["issue-prefix"] : null));

  // 6c. The capabilities the app takes: every com.ks: coordinate is a ks-utility module, a test kit
  // stays in tests, an Android-only module in Android targets, and, when the app lists the modules it
  // takes, nothing outside them and what they bring (typescript/tools/capability-check.mjs, AST-045).
  problems.push(...appCapabilityProblems(
    named(/\.gradle\.kts$/).map((f) => ({ path: rel(f).replaceAll("\\", "/"), text: read(f) })),
    read(join(root, "gradle/libs.versions.toml")),
    Array.isArray(modulesSetting) ? modulesSetting.filter((x) => typeof x === "string") : null,
  ));

  // Only ks-utility's published modules, and no other app's repository as a dependency
  // (specs/plan-modules.md).
  for (const f of deps) {
    for (const m of read(f).matchAll(/["']com\.ks:(utility[\w-]*)/g)) {
      if (!PUBLIC_MODULES.has(m[1])) problems.push(`${rel(f)}: com.ks:${m[1]} is not a module apps use (com.ks:${[...PUBLIC_MODULES].join(", com.ks:")})`);
    }
  }
  for (const m of read(join(root, ".gitmodules")).matchAll(/url\s*=\s*\S*(?:kumasumit|kslabs-apps)\/([\w-]+?)(?:\.git)?\/?\s*$/gm)) {
    if (m[1] !== "ks-core" && m[1] !== "ks-utility") problems.push(`.gitmodules: ${m[1]} is another app's repository; no app depends on another app (shared code lives in ks-core)`);
  }

  // 7. The ks-utility pin: the declarations the app's stack must make, all the newest tag
  // (typescript/tools/pin-check.mjs, AST-023).
  problems.push(...pinProblems(root, all, { newest, allowDev, devCommit, requireSubmodule }));

  // 8. The app's workflows call ks-utility's shared workflows and actions at @release, the branch that
  //    moves only with a ks-utility tag: nothing to bump, and nothing untagged. A DEV build may call
  //    them at @main or a full commit SHA, to try a change on an app's pilot branch. And they keep the
  //    production secrets in the environment "production".
  for (const f of all.filter((f) => isWorkflow(rel(f)))) {
    const text = read(f);
    for (const m of text.matchAll(/(?:kumasumit|kslabs-apps)\/ks-(?:core|utility)\/\.github\/(?:workflows|actions)\/([\w.-]+)@([\w./-]+)/g)) {
      const pilot = m[2] === "main" || GIT_OID_FULL_LOWER.test(m[2]);
      if (m[2] === "release" || (allowDev && pilot)) continue;
      problems.push(`${rel(f)} calls ks-utility's ${m[1]} at @${m[2]}; use @release${allowDev || pilot ? " (@main or a full commit SHA is for a DEV build on a pilot branch, never for what reaches the app's main)" : ""}`);
    }
    problems.push(...workflowSecretProblems(rel(f), text));
    problems.push(...workflowOldRepoProblems(rel(f), text));
  }

  // 9. When `test-suite/suite.json` is present, validate its schema, scripts, and D80 core budgets.
  // Legacy script-only `test-suite/` folders without `suite.json` are skipped until migrated.
  if (existsSync(join(root, "test-suite", "suite.json"))) {
    const loaded = loadAndValidateSuite(root, { checkScripts: true });
    for (const err of loaded.errors) problems.push(`test-suite: ${err}`);
    if (loaded.errors.length === 0 && loaded.suite && loaded.cases) {
      const coreCases = selectCases(loaded.cases, { includeLarge: true }).selected.filter((c) => c.level === "core");
      const budget = checkBudgets(coreCases, loaded.suite.devices, {
        maxDeviceSeconds: loaded.suite.maxDeviceSeconds,
        maxTotalSeconds: loaded.suite.maxTotalSeconds,
      });
      for (const err of budget.errors) problems.push(`test-suite: ${err}`);
      const suiteMetaRaw = read(join(root, "ks-suite.json"));
      if (suiteMetaRaw) {
        try {
          const suiteMeta = JSON.parse(suiteMetaRaw);
          if (Array.isArray(suiteMeta.platforms)) {
            for (const dev of loaded.suite.devices) {
              const asPlatform = dev === "mac" ? "macos" : dev;
              if (!suiteMeta.platforms.includes(asPlatform) && !suiteMeta.platforms.includes(dev)) {
                problems.push(`test-suite: device "${dev}" is not in ks-suite.json platforms; add "${asPlatform}" to ks-suite.json or remove "${dev}" from test-suite/suite.json`);
              }
            }
          }
        } catch { /* reported earlier */ }
      }
    }
  }
  return [...new Set(problems)];
}

function main(argv) {
  const [root, ...rest] = argv;
  const at = rest.indexOf("--artifacts");
  if (root && at >= 0) {
    let on = false;
    try { on = JSON.parse(read(join(root, "ks-suite-check.json")) || "{}")["no-ffmpeg"] === true; } catch { /* the main check reports it */ }
    if (!on) { console.log('ks-suite-check: artifact scan off ("no-ffmpeg" is not true in ks-suite-check.json).'); return 0; }
    const problems = artifactProblems(rest.slice(at + 1));
    for (const p of problems) console.log(`::error::ks-suite-check: ${p}`);
    console.log(problems.length ? `ks-suite-check: ${problems.length} problem(s) in the built files.` : "ks-suite-check: built files OK (no FFmpeg, libav or libVLC).");
    return problems.length ? 1 : 0;
  }
  if (!root) { console.error("usage: suite-check.mjs <app dir> [--newest <tag> --newest-commit <sha>] [--rehearsal [--dev-commit <sha>]] [--require-submodule]"); return 2; }
  const opt = (name) => { const i = rest.indexOf(name); return i >= 0 ? rest[i + 1] : undefined; };
  const tag = opt("--newest");
  const commit = opt("--newest-commit");
  const here = dirname(fileURLToPath(import.meta.url));
  const problems = suiteCheck(root, { newest: tag && commit ? { tag, commit } : null, langTool: join(here, "lang.mjs"), allowDev: rest.includes("--rehearsal"), devCommit: opt("--dev-commit") ?? null, requireSubmodule: rest.includes("--require-submodule") });
  problems.push(...ciProblems(root), ...soloProblems(root, process.env));
  const warnings = [
    ...updateMigrationWarnings(root),
    ...desktopIconWarnings(root),
    ...desktopRuntimeWarnings(root),
    ...skillFolderWarnings(root),
  ];
  for (const w of warnings) console.log(`::warning::ks-suite-check: ${w}`);
  for (const p of problems) console.log(`::error::ks-suite-check: ${p}`);
  const warnNote = warnings.length ? ` (${warnings.length} warning(s))` : "";
  console.log(problems.length ? `ks-suite-check: ${problems.length} problem(s)${warnNote}.` : `ks-suite-check: OK${warnNote}.`);
  return problems.length ? 1 : 0;
}

if (process.argv[1] && fileURLToPath(import.meta.url) === process.argv[1]) process.exit(main(process.argv.slice(2)));
