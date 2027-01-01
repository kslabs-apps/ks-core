#!/usr/bin/env node
// ready-to-tag: pre-tag release readiness gate for KS-Suite apps (Spec 03 §2).
// Node's standard library only. Changes nothing and pushes nothing.
//
//   node ready-to-tag.mjs <tag> [--dir <app-dir>] [--repo <owner/name>] [--record <file>] [--json] [--help]
//
// Checks 7 gates and prints one line per gate. Exit code 0 only when all pass.

import { execFileSync } from "node:child_process";
import { existsSync, readdirSync, readFileSync, realpathSync, statSync } from "node:fs";
import { basename, dirname, join, relative, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { ciProblem } from "../../scripts/cut-release.mjs";
import { environmentProblems } from "./environment-check.mjs";
import { suiteCheck } from "./suite-check.mjs";

const RELEASE_SECRETS = JSON.parse(readFileSync(new URL("../../shared/release-secrets.json", import.meta.url), "utf8"));
const KS_UTILITY_REPO = process.env.KS_UTILITY_REPO || "kslabs-apps/ks-core";

export const PLATFORM_TAG_NAMES = {
  android: "Android",
  "google-tv": "Google TV",
  mac: "macOS",
  windows: "Windows",
  chrome: "Chrome",
};

const TAG_RE = /^(?:(android|google-tv|mac|windows|chrome)-)?v(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)$/;
const SKIP_DIRS = new Set([".git", "node_modules", "target", "build", ".gradle", "dist", "ks-utility", ".idea", ".kotlin", "graphify-out", "fixtures"]);
const DEFAULT_RECORD_PATH = ".local/ready-to-tag.json";

const HELP_TEXT = `Usage: node ready-to-tag.mjs <tag> [options]

Checks 7 pre-tag release gates inside an app folder. Changes nothing and pushes nothing.

  <tag>             Release tag: vX.Y.Z or (android|google-tv|mac|windows|chrome)-vX.Y.Z
  --dir <path>      App repository directory (default: .)
  --repo <slug>     Override GitHub repository slug (<owner>/<repo>)
  --record <file>   Path to local test/self-test record JSON (default: ${DEFAULT_RECORD_PATH})
  --json            Print machine-readable JSON result
  --help, -h        Show this help message

Exit code: 0 only when all 7 gates pass; 1 if any gate fails or is not checked; 2 on usage error.
`;

export function parseTag(tag) {
  const m = TAG_RE.exec(String(tag ?? "").trim());
  if (!m) return null;
  const platform = m[1] ?? "all";
  const parts = [Number(m[2]), Number(m[3]), Number(m[4])];
  return { tag: m[0], platform, version: parts.join("."), parts };
}

export const compareVersions = (a, b) => a[0] - b[0] || a[1] - b[1] || a[2] - b[2];

export function parseRepoSlug(remoteUrl) {
  const m = /github\.com[:/]([\w.-]+\/[\w.-]+?)(?:\.git)?\/?$/i.exec(String(remoteUrl ?? "").trim());
  return m ? m[1] : null;
}

function defaultRunGit(dir, args) {
  return execFileSync("git", ["-C", dir, ...args], { encoding: "utf8", stdio: ["ignore", "pipe", "pipe"] }).trim();
}

function defaultGhApi(path) {
  const raw = execFileSync("gh", ["api", path], { encoding: "utf8", stdio: ["ignore", "pipe", "pipe"] });
  return JSON.parse(raw);
}

function defaultGhStatusApi(path) {
  try {
    return { ok: true, status: 200, data: defaultGhApi(path) };
  } catch (e) {
    const msg = String(e.stderr || e.message || "").trim();
    const m = /HTTP\s+(\d{3})/.exec(msg);
    const status = m ? Number(m[1]) : 0;
    return { ok: false, status, error: msg.split("\n")[0] || "request failed" };
  }
}

function walkFiles(root) {
  const out = [];
  const walk = (dir) => {
    let entries;
    try { entries = readdirSync(dir, { withFileTypes: true }); } catch { return; }
    for (const e of entries) {
      if (e.isDirectory()) {
        if (!SKIP_DIRS.has(e.name)) walk(join(dir, e.name));
      } else if (e.isFile()) {
        out.push(join(dir, e.name));
      }
    }
  };
  walk(root);
  return out;
}

function readText(file) {
  try { return readFileSync(file, "utf8"); } catch { return ""; }
}

function gate(id, name, status, detail, fix = "") {
  return { id, name, status, detail, fix };
}

/** Detect app kind, platforms, and release.yml flags from the repository. */
export function detectAppConfig(dir) {
  const releaseYml = readText(join(dir, ".github/workflows/release.yml"));
  const code = releaseYml.split("\n").filter((l) => !/^\s*#/.test(l)).join("\n");
  const hasSettingsGradle = existsSync(join(dir, "settings.gradle.kts"));
  const hasTauriConf = walkFiles(dir).some((f) => basename(f) === "tauri.conf.json");
  const isTauriWorkflow = /tauri-app-release-check\.yml/.test(code);
  const isKotlinWorkflow = /kotlin-app-release\.yml/.test(code);
  const isOwnReleasePublish = /own-release-publish\.yml/.test(code);
  const isHybridWorkflow = isKotlinWorkflow && isOwnReleasePublish;
  const kind = isHybridWorkflow
    ? "kotlin"
    : isTauriWorkflow || hasTauriConf
      ? "tauri"
      : isKotlinWorkflow || hasSettingsGradle
        ? "kotlin"
        : existsSync(join(dir, "Cargo.toml"))
          ? "rust-native"
          : "unknown";

  const platforms = new Set();
  if (isKotlinWorkflow) {
    // Android is enabled unless `android-module: ""` explicitly disables it; default phone apps have android.
    const explicitAndroidOff = /android-module:\s*["']?\s*["']?\s*$/m.test(code);
    const hasAndroidModule = /android-module:\s*["']?:/.test(code);
    const hasAndroidDir = existsSync(join(dir, "mobile/android/build.gradle.kts"));
    if (hasAndroidModule || (!explicitAndroidOff && hasAndroidDir)) platforms.add("android");
    if (/tv-module:\s*["']?:/.test(code)) platforms.add("google-tv");
    if (/mac-module["']?\s*:\s*["']?:/.test(code)) platforms.add("mac");
    if (/windows-module["']?\s*:\s*["']?:/.test(code)) platforms.add("windows");
    if (isHybridWorkflow) {
      // Hybrid workflows build desktop packages on our own Mac/Windows PCs even when mac-module/windows-module are empty.
      if (/\bmac-v\*/.test(code) || existsSync(join(dir, "desktop/mac/build.gradle.kts"))) platforms.add("mac");
      if (/\bwindows-v\*/.test(code) || existsSync(join(dir, "desktop/windows/build.gradle.kts"))) platforms.add("windows");
      if (/\bmac-v\*/.test(code) === false && /\bwindows-v\*/.test(code) === false && !platforms.has("mac") && !platforms.has("windows")) {
        platforms.add("mac");
        platforms.add("windows");
      }
    }
  } else if (isTauriWorkflow) {
    const m = /^\s*platforms:\s*["']?([^"'\n#]+)["']?/m.exec(code);
    if (m) for (const p of m[1].trim().split(/\s+/)) if (p) platforms.add(p);
  }

  // Fallback to ks-suite.json when workflow doesn't declare platforms.
  if (platforms.size === 0) {
    const cardPath = join(dir, "ks-suite.json");
    if (existsSync(cardPath)) {
      try {
        const card = JSON.parse(readFileSync(cardPath, "utf8"));
        if (Array.isArray(card.platforms)) {
          for (const raw of card.platforms) {
            const p = String(raw).toLowerCase();
            if (p === "macos" || p === "mac") platforms.add("mac");
            else if (p === "windows") platforms.add("windows");
            else if (p === "android") platforms.add("android");
            else if (p === "google-tv" || p === "tv") platforms.add("google-tv");
            else if (p === "chrome") platforms.add("chrome");
          }
        }
      } catch { /* ignore invalid card */ }
    }
  }

  const signedUpdates = /^\s*signed-updates:\s*true\b/m.test(code);
  const usesMacCert = /\bKS_MAC_CERT_P12_BASE64\b/.test(code);
  const hasAppleSecrets = /\bAPPLE_CERTIFICATE\b/.test(code);
  const appleDevIdOptional = hasAppleSecrets
    && /mode=ad-hoc/.test(code)
    && /0\)\s*echo\s+["']?mode=ad-hoc/i.test(code);
  const usesAppleDevId = hasAppleSecrets && !appleDevIdOptional;
  const usesTmdb = walkFiles(dir).some((f) => {
    const rel = relative(dir, f);
    return (rel.startsWith(".github/workflows/") || basename(f) === "build.gradle.kts") && /\bTMDB_API_KEY\b/.test(readText(f));
  });

  return {
    kind,
    platforms: [...platforms],
    signedUpdates,
    usesMacCert,
    usesAppleDevId,
    appleDevIdOptional,
    usesTmdb,
    hasReleaseYml: releaseYml.length > 0,
  };
}

/** Determine the platforms covered by a given release tag. */
export function targetPlatformsForTag(parsed, appPlatforms) {
  if (parsed.platform !== "all") return [parsed.platform];
  return appPlatforms;
}

function normalizeRelativePath(dir, filePath) {
  const rel = relative(dir, resolve(dir, filePath)).replaceAll("\\", "/");
  return rel.startsWith("./") ? rel.slice(2) : rel;
}

function unquoteGitPath(rawPath) {
  if (rawPath.startsWith('"') && rawPath.endsWith('"')) {
    return rawPath.slice(1, -1).replace(/\\(.)/g, "$1");
  }
  return rawPath;
}

/** Gate 1: clean tree, on main, synced with origin/main, CI green on HEAD. */
export function checkGitAndCi({ dir, repo, git = defaultRunGit, ghApi = defaultGhApi, recordPath = DEFAULT_RECORD_PATH }) {
  let status;
  try { status = git(dir, ["status", "--porcelain", "-uall"]); } catch (e) {
    return gate(1, "Git & CI", "fail", `git status failed (${e.message})`, "Run this command inside a valid git checkout of the app.");
  }
  if (status) {
    const normalizedRecord = recordPath ? normalizeRelativePath(dir, recordPath) : "";
    const dirtyLines = status.split("\n").filter(Boolean).filter((line) => {
      if (!normalizedRecord || normalizedRecord.startsWith("../")) return true;
      const entry = line.length >= 4 ? line.slice(3) : "";
      if (!entry || entry.includes(" -> ")) return true;
      return unquoteGitPath(entry) !== normalizedRecord;
    });
    if (dirtyLines.length > 0) {
      return gate(1, "Git & CI", "fail", `working tree has ${dirtyLines.length} uncommitted change(s)`, "Commit, stash, or discard your local changes before tagging.");
    }
  }

  let branch;
  try { branch = git(dir, ["rev-parse", "--abbrev-ref", "HEAD"]); } catch (e) {
    return gate(1, "Git & CI", "fail", `cannot read current branch (${e.message})`, "Check out the main branch and sync it with origin/main.");
  }
  if (branch !== "main") {
    return gate(1, "Git & CI", "fail", `checked out on "${branch}", not main`, "Switch to main and merge your changes before tagging a release.");
  }

  let head;
  let remoteMain = "";
  try {
    head = git(dir, ["rev-parse", "HEAD"]);
    const ls = git(dir, ["ls-remote", "origin", "refs/heads/main"]);
    remoteMain = ls.split(/\s+/)[0] || "";
  } catch (e) {
    return gate(1, "Git & CI", "fail", `cannot compare HEAD with origin/main (${String(e.stderr || e.message).split("\n")[0]})`, "Fetch origin/main and ensure origin is reachable before tagging.");
  }
  if (!remoteMain) {
    return gate(1, "Git & CI", "fail", "origin has no refs/heads/main", "Verify the origin remote points to the app repository.");
  }
  if (head !== remoteMain) {
    return gate(1, "Git & CI", "fail", `HEAD (${head.slice(0, 7)}) does not match origin/main (${remoteMain.slice(0, 7)})`, "Sync local main with origin/main so HEAD matches origin/main exactly.");
  }

  if (!repo) {
    return gate(1, "Git & CI", "fail", "GitHub repository slug could not be determined", "Pass --repo <owner>/<name> or configure a GitHub origin remote.");
  }

  let runs;
  try {
    const answer = ghApi(`repos/${repo}/actions/runs?head_sha=${head}&per_page=100`);
    runs = Array.isArray(answer?.workflow_runs) ? answer.workflow_runs : null;
    if (!runs) throw new Error("missing workflow_runs array");
  } catch (e) {
    return gate(1, "Git & CI", "fail", `could not read CI runs (${String(e.stderr || e.message).split("\n")[0]})`, "Check gh authentication and network access, then rerun ready-to-tag.");
  }
  const problem = ciProblem(runs, head);
  if (problem) {
    return gate(1, "Git & CI", "fail", `CI on ${head.slice(0, 7)}: ${problem}`, "Wait for CI to pass or fix the failing workflow on main before tagging.");
  }
  return gate(1, "Git & CI", "pass", `clean main at ${head.slice(0, 7)} synced with origin/main, CI green`);
}

/** Extract committed literal version declarations across build/config files. */
export function findDeclaredVersions(dir) {
  const found = [];
  for (const f of walkFiles(dir)) {
    const name = basename(f);
    const rel = relative(dir, f).replaceAll("\\", "/");
    if (name === "package.json" || name === "tauri.conf.json" || name === "manifest.json") {
      let json;
      try { json = JSON.parse(readText(f)); } catch { continue; }
      if (name === "manifest.json" && !("manifest_version" in json)) continue;
      if (typeof json?.version === "string" && json.version.trim()) {
        found.push({ file: rel, field: "version", value: json.version.trim() });
      }
    } else if (name === "Cargo.toml") {
      const m = /^\[package\][^\[]*?^\s*version\s*=\s*"([^"]+)"/ms.exec(readText(f));
      if (m) found.push({ file: rel, field: "package.version", value: m[1].trim() });
    } else if (name === "gradle.properties") {
      const text = readText(f);
      for (const m of text.matchAll(/^\s*(version|versionName|VERSION_NAME)\s*=\s*([^\s#]+)/gm)) {
        found.push({ file: rel, field: m[1], value: m[2].trim() });
      }
    } else if (name.endsWith(".gradle.kts")) {
      const text = readText(f).replace(/^\s*\/\/.*$/gm, "");
      for (const [re, field] of [
        [/\bversionName\s*=\s*"([^"$]+)"/g, "versionName"],
        [/\bpackageVersion\s*=\s*"([^"$]+)"/g, "packageVersion"],
        [/^\s*version\s*=\s*"([^"$]+)"/gm, "version"],
      ]) {
        for (const m of text.matchAll(re)) found.push({ file: rel, field, value: m[1].trim() });
      }
    }
  }
  return found;
}

/** Gate 2: valid tag, platform supported, new & strictly higher than scope tags, consistent version files. */
export function checkVersion({ dir, parsed, appPlatforms = [], git = defaultRunGit }) {
  if (!parsed) {
    return gate(2, "Version", "fail", "invalid tag syntax", "Use vX.Y.Z or (android|google-tv|mac|windows|chrome)-vX.Y.Z with no leading zeroes.");
  }

  if (parsed.platform !== "all" && appPlatforms.length > 0 && !appPlatforms.includes(parsed.platform)) {
    return gate(2, "Version", "fail", `this app has no ${parsed.platform} build (supports: ${appPlatforms.join(", ")})`, `Use a tag for one of this app's platforms (${appPlatforms.join(", ")}) or v${parsed.version}.`);
  }

  let localTags = [];
  let remoteTags = [];
  try {
    const lt = git(dir, ["tag", "-l"]);
    localTags = lt ? lt.split("\n").map((s) => s.trim()).filter(Boolean) : [];
    const rt = git(dir, ["ls-remote", "--tags", "--refs", "origin"]);
    remoteTags = rt
      ? rt.split("\n").map((l) => l.split("\t")[1]?.replace(/^refs\/tags\//, "") ?? "").filter(Boolean)
      : [];
  } catch (e) {
    return gate(2, "Version", "fail", `could not read existing tags (${String(e.stderr || e.message).split("\n")[0]})`, "Check git remote connectivity and retry ready-to-tag.");
  }

  const allTags = [...new Set([...localTags, ...remoteTags])];
  if (allTags.includes(parsed.tag)) {
    return gate(2, "Version", "fail", `tag ${parsed.tag} already exists`, "Bump to a newer unused version number; never reuse or move an existing tag.");
  }

  const higher = [];
  for (const t of allTags) {
    const other = parseTag(t);
    if (!other) continue;
    const sameScope = parsed.platform === "all" || other.platform === "all" || other.platform === parsed.platform;
    if (sameScope && compareVersions(other.parts, parsed.parts) >= 0) higher.push(other);
  }
  if (higher.length > 0) {
    const top = higher.sort((a, b) => compareVersions(a.parts, b.parts)).at(-1);
    return gate(2, "Version", "fail", `${parsed.tag} is not higher than existing tag ${top.tag}`, `Choose a version strictly higher than ${top.tag} for this release scope.`);
  }

  const declared = findDeclaredVersions(dir);
  const nonZero = declared.filter((d) => d.value !== "0.0.0");
  const mismatched = nonZero.filter((d) => d.value !== parsed.version);
  if (mismatched.length > 0) {
    const summary = mismatched.slice(0, 4).map((d) => `${d.file}=${d.value}`).join(", ");
    return gate(2, "Version", "fail", `version mismatch in ${summary} (expected ${parsed.version} or placeholder 0.0.0)`, `Set those version fields to 0.0.0 (tag-driven) or update every file to ${parsed.version}.`);
  }
  if (nonZero.length > 0 && nonZero.length < declared.length) {
    const mixed = declared.slice(0, 4).map((d) => `${d.file}=${d.value}`).join(", ");
    return gate(2, "Version", "fail", `mixed versions across files (${mixed})`, `Make all version files agree on ${parsed.version} or keep every file at 0.0.0.`);
  }

  const note = declared.length === 0 ? "no hardcoded version files" : nonZero.length ? `matches ${nonZero.length} file(s)` : `${declared.length} file(s) at 0.0.0 (tag-driven)`;
  return gate(2, "Version", "pass", `${parsed.tag} is new, higher than previous tags, ${note}`);
}

function isValidIsoDate(dateStr) {
  const m = /^(\d{4})-(\d{2})-(\d{2})$/.exec(dateStr);
  if (!m) return false;
  const [y, mo, d] = [Number(m[1]), Number(m[2]), Number(m[3])];
  if (mo < 1 || mo > 12 || d < 1 || d > 31) return false;
  const dt = new Date(Date.UTC(y, mo - 1, d));
  return dt.getUTCFullYear() === y && dt.getUTCMonth() === mo - 1 && dt.getUTCDate() === d;
}

/** Gate 3: CHANGELOG.md has a dated section for this tag with non-empty text. */
export function checkChangelog({ dir, parsed, file = "CHANGELOG.md" }) {
  const path = join(dir, file);
  if (!existsSync(path)) {
    return gate(3, "Changelog", "fail", `${file} is missing`, `Create ${file} with a dated "## [${parsed.version}] - YYYY-MM-DD" section describing this release.`);
  }
  const lines = readText(path).replace(/\r\n/g, "\n").split("\n");
  const expectedHeadings = parsed.platform === "all"
    ? [parsed.version]
    : ["mac", "windows", "chrome"].includes(parsed.platform)
      ? [`${PLATFORM_TAG_NAMES[parsed.platform]} ${parsed.version}`]
      : [`${PLATFORM_TAG_NAMES[parsed.platform]} ${parsed.version}`, parsed.version];

  let foundIdx = -1;
  let matchedHeading = "";
  let matchedDate = "";
  for (let i = 0; i < lines.length; i++) {
    for (const h of expectedHeadings) {
      const esc = h.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
      const m = new RegExp(`^## \\[${esc}\\] - (\\d{4}-\\d{2}-\\d{2})\\s*$`).exec(lines[i]);
      if (m) {
        foundIdx = i;
        matchedHeading = h;
        matchedDate = m[1];
        break;
      }
    }
    if (foundIdx >= 0) break;
  }

  if (foundIdx < 0) {
    const want = `## [${expectedHeadings[0]}] - YYYY-MM-DD`;
    return gate(3, "Changelog", "fail", `${file} has no dated section "${want}"`, `Add "${want}" with release notes to ${file} before tagging.`);
  }
  if (!isValidIsoDate(matchedDate)) {
    return gate(3, "Changelog", "fail", `${file} section "${matchedHeading}" has invalid date ${matchedDate}`, `Replace ${matchedDate} in ${file} with a valid YYYY-MM-DD release date.`);
  }

  const bodyLines = [];
  for (let i = foundIdx + 1; i < lines.length; i++) {
    if (/^##\s+/.test(lines[i])) break;
    bodyLines.push(lines[i]);
  }
  const cleaned = bodyLines.join("\n").replace(/<!--[\s\S]*?-->/g, "").trim();
  if (!cleaned) {
    return gate(3, "Changelog", "fail", `${file} section "## [${matchedHeading}] - ${matchedDate}" is empty`, `Write release notes under "## [${matchedHeading}] - ${matchedDate}" in ${file}.`);
  }
  return gate(3, "Changelog", "pass", `${file} has "## [${matchedHeading}] - ${matchedDate}" with text`);
}

function defaultFetchNewestUtility(git) {
  const out = execFileSync("git", ["ls-remote", "--tags", `https://github.com/${KS_UTILITY_REPO}.git`, "v*"], {
    encoding: "utf8",
    stdio: ["ignore", "pipe", "pipe"],
  }).trim();
  const tags = [];
  const peeled = new Map();
  const direct = new Map();
  for (const line of out.split("\n")) {
    const [sha, ref] = line.split("\t");
    if (!sha || !ref) continue;
    const raw = ref.replace(/^refs\/tags\//, "");
    if (raw.endsWith("^{}")) {
      const name = raw.slice(0, -3);
      if (/^v\d+\.\d+\.\d+$/.test(name)) peeled.set(name, sha);
    } else if (/^v\d+\.\d+\.\d+$/.test(raw)) {
      direct.set(raw, sha);
      tags.push(raw);
    }
  }
  if (tags.length === 0) throw new Error(`no vX.Y.Z tags found in ${KS_UTILITY_REPO}`);
  tags.sort((a, b) => compareVersions(parseTag(a).parts, parseTag(b).parts));
  const tag = tags.at(-1);
  const commit = peeled.get(tag) ?? direct.get(tag);
  return { tag, commit };
}

/** Gate 4: strict suite-check.mjs with the newest ks-core tag and commit. */
export function checkSuite({ dir, newest = null, fetchNewest = defaultFetchNewestUtility, runSuiteCheck = suiteCheck, langTool = fileURLToPath(new URL("./lang.mjs", import.meta.url)) }) {
  let pin = newest;
  if (!pin) {
    try { pin = fetchNewest(); } catch (e) {
      return gate(4, "Suite check", "fail", `could not fetch newest ${KS_UTILITY_REPO} tag (${String(e.stderr || e.message).split("\n")[0]})`, `Verify network access to github.com/${KS_UTILITY_REPO} and retry ready-to-tag.`);
    }
  }
  const problems = runSuiteCheck(dir, { newest: pin, langTool, allowDev: false, requireSubmodule: true });
  if (problems.length > 0) {
    const first = problems[0].replace(/\s+/g, " ").trim();
    const more = problems.length > 1 ? ` (+${problems.length - 1} more)` : "";
    return gate(4, "Suite check", "fail", `${first}${more}`, "Fix the reported ks-suite-check issue(s) and update the ks-core pin to the newest tag before tagging.");
  }
  return gate(4, "Suite check", "pass", `strict suite-check passed against ${pin.tag}`);
}

/** Determine secret names needed by this release (never values). */
export function requiredSecretsForRelease(appConfig, targetPlatforms, manifest = RELEASE_SECRETS.secrets) {
  const needed = [];
  const hasAndroid = targetPlatforms.includes("android") || targetPlatforms.includes("google-tv");
  const hasDesktop = targetPlatforms.includes("mac") || targetPlatforms.includes("windows");

  for (const s of manifest) {
    if (!s.kinds.includes(appConfig.kind)) continue;
    if (s.required) {
      if (/^(DEV_)?(KEYSTORE_|KEY_)/.test(s.name) && !hasAndroid) continue;
      needed.push(s);
    } else if (s.name === "KS_UPDATE_KEY" && (hasDesktop || appConfig.signedUpdates)) {
      needed.push(s);
    } else if (/^KS_MAC_CERT_/.test(s.name) && targetPlatforms.includes("mac") && appConfig.usesMacCert) {
      needed.push(s);
    } else if (/^APPLE_/.test(s.name) && targetPlatforms.includes("mac")) {
      if (appConfig.usesAppleDevId) {
        needed.push(s);
      } else if (appConfig.appleDevIdOptional) {
        needed.push({ ...s, optionalCheck: true, allOrNoneGroup: "APPLE_*" });
      }
    } else if (s.name === "TMDB_API_KEY" && appConfig.usesTmdb) {
      needed.push(s);
    } else if (s.name === "KS_SITE_DISPATCH_TOKEN" && s.environment === "organization") {
      needed.push({ ...s, optionalCheck: true });
    }
  }
  return needed;
}

/** Gate 5: verify every needed secret exists BY NAME across repo, production env, and org. Never reads/prints values. */
export function checkSecrets({ repo, appConfig, targetPlatforms, ghStatusApi = defaultGhStatusApi, manifest = RELEASE_SECRETS.secrets }) {
  if (!repo) {
    return gate(5, "Signing secrets", "not_checked", "not checked (repository slug unknown)", "Pass --repo <owner>/<name> to check signing secret names.");
  }
  const owner = repo.split("/")[0];
  const needed = requiredSecretsForRelease(appConfig, targetPlatforms, manifest);
  const scopes = [...new Set(needed.map((s) => s.environment || "repo"))];
  const namesByScope = new Map();
  const unreadableByScope = new Map();

  for (const scope of scopes) {
    const path = scope === "production"
      ? `repos/${repo}/environments/production/secrets?per_page=100`
      : scope === "organization"
        ? `orgs/${owner}/actions/secrets?per_page=100`
        : `repos/${repo}/actions/secrets?per_page=100`;
    const res = ghStatusApi(path);
    if (!res.ok) {
      unreadableByScope.set(scope, { scope, status: res.status, error: res.error });
      continue;
    }
    const list = res.data?.secrets;
    if (!Array.isArray(list)) {
      unreadableByScope.set(scope, { scope, status: res.status, error: "response missing secrets array" });
      continue;
    }
    // Store NAMES only — never touch any other field.
    namesByScope.set(scope, new Set(list.map((x) => x.name).filter((n) => typeof n === "string")));
  }

  const missing = [];
  const notChecked = [];
  const notCheckedScopes = new Set();
  const optionalNotes = [];
  const appleGroup = [];
  for (const s of needed) {
    const scope = s.environment || "repo";
    const set = namesByScope.get(scope);
    if (!set) {
      const u = unreadableByScope.get(scope);
      if (s.optionalCheck) {
        optionalNotes.push(`${s.name} (${scope}: HTTP ${u?.status || "err"} not checked)`);
      } else {
        notChecked.push(`${s.name} (${scope})`);
        notCheckedScopes.add(scope);
      }
      continue;
    }
    if (s.allOrNoneGroup === "APPLE_*") {
      appleGroup.push({ name: s.name, scope, present: set.has(s.name) });
      continue;
    }
    if (!set.has(s.name) && !s.optionalCheck) {
      missing.push(`${s.name} (${scope})`);
    }
  }

  if (appleGroup.length > 0) {
    const presentCount = appleGroup.filter((x) => x.present).length;
    if (presentCount === 0) {
      optionalNotes.push("macOS signing: ad-hoc (0 of 6 optional APPLE_* secrets set)");
    } else if (presentCount === appleGroup.length) {
      optionalNotes.push(`macOS signing: Developer ID (all ${appleGroup.length} APPLE_* secrets set)`);
    } else {
      const absent = appleGroup.filter((x) => !x.present).map((x) => `${x.name} (${x.scope})`);
      missing.push(`partial APPLE_* set (${presentCount}/${appleGroup.length}): missing ${absent.join(", ")}`);
    }
  }

  if (missing.length > 0) {
    return gate(5, "Signing secrets", "fail", `missing secret(s): ${missing.join(", ")}`, "Add the missing secret(s) with KS-Suite/scripts/sync-prod-secrets.sh before tagging.");
  }
  if (notChecked.length > 0) {
    const scopeSummary = [...notCheckedScopes]
      .map((scope) => {
        const u = unreadableByScope.get(scope);
        return `${scope}: HTTP ${u?.status || "err"}`;
      })
      .join(", ");
    return gate(
      5,
      "Signing secrets",
      "not_checked",
      `not checked (${scopeSummary}): ${notChecked.join(", ")}`,
      "Re-run with a token permitted to list secret names (or confirm those secret names in GitHub Settings).",
    );
  }
  const checkedCount = needed.filter((s) => !s.optionalCheck).length;
  const noteSuffix = optionalNotes.length > 0 ? `; optional: ${optionalNotes.join("; ")}` : "";
  return gate(5, "Signing secrets", "pass", `all ${checkedCount} required secret name(s) exist (names only)${noteSuffix}`);
}

/** Gate 6: environment-check.mjs passes for the repository's production environment. */
export function checkEnvironment({ repo, ghApi = defaultGhApi, ghStatusApi = defaultGhStatusApi }) {
  if (!repo) {
    return gate(6, "Environment", "fail", "repository slug unknown", "Pass --repo <owner>/<name> so environment-check can inspect production.");
  }
  let handsFree = false;
  const varRes = ghStatusApi(`repos/${repo}/actions/variables/KS_HANDS_FREE_RELEASE`);
  if (varRes.ok && varRes.data?.value === "true") handsFree = true;
  const get = (path) => ghApi(`repos/${repo}/${path}`);
  const problems = environmentProblems(get, handsFree);
  if (problems.length > 0) {
    return gate(6, "Environment", "fail", problems.join("; "), "Repair the production environment protection rules with KS-Suite/scripts/sync-prod-secrets.sh before tagging.");
  }
  return gate(6, "Environment", "pass", `production environment of ${repo} is protected`);
}

/** Gate 7: local tests & DEV self-test record matches HEAD on every released platform. */
export function checkLocalRecord({ dir, targetPlatforms, git = defaultRunGit, recordPath = DEFAULT_RECORD_PATH }) {
  let head;
  try { head = git(dir, ["rev-parse", "HEAD"]); } catch (e) {
    return gate(7, "Local record", "fail", `cannot read HEAD (${e.message})`, "Run this inside a valid git checkout.");
  }
  const absRecord = resolve(dir, recordPath);
  if (!existsSync(absRecord)) {
    return gate(
      7,
      "Local record",
      "fail",
      `missing ${recordPath}`,
      `Run the app's tests and DEV self-test on ${head.slice(0, 7)} for ${targetPlatforms.join(", ") || "all platforms"} and save the pass record to ${recordPath}.`,
    );
  }
  let rec;
  try { rec = JSON.parse(readFileSync(absRecord, "utf8")); } catch (e) {
    return gate(7, "Local record", "fail", `invalid JSON in ${recordPath} (${e.message})`, `Fix or regenerate ${recordPath} after running local tests and DEV self-test.`);
  }
  if (typeof rec?.commit !== "string" || !rec.commit.trim()) {
    return gate(7, "Local record", "fail", `${recordPath} has no commit SHA`, `Re-run tests and DEV self-test and record commit ${head} in ${recordPath}.`);
  }
  if (rec.commit !== head && !(rec.commit.length >= 7 && head.startsWith(rec.commit))) {
    return gate(7, "Local record", "fail", `${recordPath} is for ${rec.commit.slice(0, 7)}, not HEAD ${head.slice(0, 7)}`, `Re-run local tests and DEV self-test on ${head.slice(0, 7)} and update ${recordPath}.`);
  }
  const platforms = targetPlatforms.length > 0 ? targetPlatforms : ["all"];
  const missingTests = [];
  const missingSelfTest = [];
  for (const p of platforms) {
    if (rec?.tests?.[p] !== "pass") missingTests.push(p);
    if (rec?.selftest?.[p] !== "pass") missingSelfTest.push(p);
  }
  if (missingTests.length || missingSelfTest.length) {
    const parts = [];
    if (missingTests.length) parts.push(`tests not passed for ${missingTests.join(", ")}`);
    if (missingSelfTest.length) parts.push(`DEV self-test not passed for ${missingSelfTest.join(", ")}`);
    return gate(7, "Local record", "fail", parts.join("; "), `Run the failing test/DEV self-test platform(s) on ${head.slice(0, 7)} and update ${recordPath}.`);
  }
  return gate(7, "Local record", "pass", `tests and DEV self-test passed on ${head.slice(0, 7)} (${platforms.join(", ")})`);
}

/** Run all 7 gates and return structured summary. */
export function runReadyToTag(tagArg, opts = {}) {
  const dir = resolve(opts.dir ?? ".");
  const parsed = parseTag(tagArg);
  const git = opts.git ?? defaultRunGit;
  const ghApi = opts.ghApi ?? defaultGhApi;
  const ghStatusApi = opts.ghStatusApi ?? defaultGhStatusApi;

  let repo = opts.repo ?? null;
  if (!repo) {
    try { repo = parseRepoSlug(git(dir, ["remote", "get-url", "origin"])); } catch { repo = null; }
  }

  const appConfig = opts.appConfig ?? detectAppConfig(dir);
  const targetPlatforms = parsed ? targetPlatformsForTag(parsed, appConfig.platforms) : appConfig.platforms;

  const recordPath = opts.record ?? DEFAULT_RECORD_PATH;
  const gates = [
    checkGitAndCi({ dir, repo, git, ghApi, recordPath }),
    checkVersion({ dir, parsed, appPlatforms: appConfig.platforms, git }),
    parsed
      ? checkChangelog({ dir, parsed })
      : gate(3, "Changelog", "fail", "cannot check changelog without a valid tag", "Provide a valid tag (vX.Y.Z or <platform>-vX.Y.Z)."),
    checkSuite({ dir, newest: opts.newest, fetchNewest: opts.fetchNewest, runSuiteCheck: opts.runSuiteCheck, langTool: opts.langTool }),
    checkSecrets({ repo, appConfig, targetPlatforms, ghStatusApi, manifest: opts.manifest }),
    checkEnvironment({ repo, ghApi, ghStatusApi }),
    checkLocalRecord({ dir, targetPlatforms, git, recordPath }),
  ];

  const ok = gates.every((g) => g.status === "pass");
  return { tag: tagArg, dir, repo, platforms: targetPlatforms, ok, gates };
}

export function formatResult(result) {
  const lines = [];
  for (const g of result.gates) {
    const label = g.status === "pass" ? "PASS" : g.status === "not_checked" ? "NOT CHECKED" : "FAIL";
    const fix = g.status !== "pass" && g.fix ? ` Fix: ${g.fix}` : "";
    lines.push(`[${label}] ${g.id}. ${g.name}: ${g.detail}${fix}`);
  }
  const passed = result.gates.filter((g) => g.status === "pass").length;
  lines.push(result.ok ? `ready-to-tag: OK (${passed}/7 gates passed).` : `ready-to-tag: REFUSED (${passed}/7 gates passed).`);
  return lines.join("\n");
}

function parseCliArgs(argv) {
  const o = { tag: null, dir: ".", repo: null, record: DEFAULT_RECORD_PATH, json: false, help: false };
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    if (a === "--help" || a === "-h") o.help = true;
    else if (a === "--json") o.json = true;
    else if (a === "--dir" && i + 1 < argv.length) o.dir = argv[++i];
    else if (a === "--repo" && i + 1 < argv.length) o.repo = argv[++i];
    else if (a === "--record" && i + 1 < argv.length) o.record = argv[++i];
    else if (a.startsWith("-")) throw new Error(`unknown option: ${a}`);
    else if (o.tag === null) o.tag = a;
    else throw new Error(`unexpected argument: ${a}`);
  }
  return o;
}

function main(argv) {
  let opts;
  try { opts = parseCliArgs(argv); } catch (e) {
    console.error(`ready-to-tag: ${e.message}\n${HELP_TEXT}`);
    return 2;
  }
  if (opts.help) {
    process.stdout.write(HELP_TEXT);
    return 0;
  }
  if (!opts.tag) {
    console.error(HELP_TEXT);
    return 2;
  }
  const result = runReadyToTag(opts.tag, opts);
  if (opts.json) process.stdout.write(`${JSON.stringify(result, null, 2)}\n`);
  else process.stdout.write(`${formatResult(result)}\n`);
  return result.ok ? 0 : 1;
}

if (process.argv[1] && realpathSync(fileURLToPath(import.meta.url)) === realpathSync(process.argv[1])) {
  process.exit(main(process.argv.slice(2)));
}
