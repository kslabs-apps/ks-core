#!/usr/bin/env node
// Decides which KS-Suite app repositories are affected by a list of changed files in ks-utility,
// so notify-apps.yml only dispatches ks-utility-bump to apps whose stack or modules actually
// changed instead of triggering redundant CI across every app on engine-only tags.
// Node's standard library only.
//
//   git diff --name-only <prev-tag> <new-tag> | node typescript/tools/affected-apps.mjs [--json]
//
// Empty input (e.g. first tag or unknown diff) falls back to ALL_APPS so no app is ever missed.

import { readFileSync } from "node:fs";
import { dirname, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { dependantsOf, edgesAt, edgesAtRev, graphOf, SHIPPED } from "./module-graph.mjs";

export const KOTLIN_APPS = [
  "ks-beam",
  "ks-jaiplayer",
  "ks-ludo",
  "ks-streamflix",
  "ks-tv-launcher",
  "ks-vault",
  "ks-expense-manager",
  "ks-zipextractor",
];

export const TAURI_APPS = [
  "ks-download-manager",
  "ks-forge",
];

export const RUST_APPS = [
  "ks-code",
];

export const PLAYBACK_APPS = [
  "ks-jaiplayer",
  "ks-streamflix",
];

export const ARCHIVE_APPS = [
  "ks-zipextractor",
];

export const FILE_APPS = [
  "ks-streamflix",
];

// The app lock: KS Vault joins when it moves from its own copy (specs/applock-android.md).
export const APPLOCK_APPS = [
  "ks-expense-manager",
];

// The shared updater's screens (D67): an app joins when it moves from its own copy.
export const UPDATE_UI_APPS = [
  "ks-jaiplayer",
  "ks-ludo",
  "ks-vault",
  "ks-expense-manager",
  "ks-zipextractor",
];

export const ALL_APPS = [...KOTLIN_APPS, ...TAURI_APPS, ...RUST_APPS];

export const DEFAULT_OWNER = process.env.GITHUB_REPOSITORY_OWNER || "kslabs-apps";

/** An app that belongs to another owner than this repository. None now. */
export const APP_OWNERS = {};

/** The repository of each app id (D60). The ids stay: they are in package names, issue ids and file names. */
export const APP_SLUGS = {
  "ks-beam": "kiran-beam",
  "ks-code": "karya-code",
  "ks-download-manager": "garuda-downloader",
  "ks-expense-manager": "dhan-khata",
  "ks-forge": "agni-forge",
  "ks-jaiplayer": "jaiplayer",
  "ks-ludo": "pachisi-ludo",
  "ks-streamflix": "griha-hub",
  "ks-tv-launcher": "sushma-tv",
  "ks-vault": "kavach-vault",
  "ks-zipextractor": "potli-zip",
};

/** Returns the GitHub `owner/repo` full name for a KS-Suite app repository. */
export function repoFullName(app) {
  return `${APP_OWNERS[app] ?? DEFAULT_OWNER}/${APP_SLUGS[app] ?? app}`;
}

export const APP_REPOS = Object.fromEntries(ALL_APPS.map((app) => [app, repoFullName(app)]));

/**
 * The apps that include a standalone Kotlin build of kotlin/ themselves (its own settings.gradle.kts,
 * included by the app with includeBuild). Which app includes which module is the one thing the build
 * files of ks-utility cannot say; what a module needs from another is read from them, so an app that
 * includes file-engine is also affected by a change in archive-engine, which file-engine includes
 * (AST-026, KU-048). A module no app includes itself (media-core) is affected through its dependants.
 */
export const MODULE_APPS = {
  "playback-engine": PLAYBACK_APPS,
  "playback-ui": PLAYBACK_APPS,
  "utility-app-update-ui": UPDATE_UI_APPS,
  "archive-engine": ARCHIVE_APPS,
  "file-engine": FILE_APPS,
  "file-engine-android": FILE_APPS,
  "utility-applock-android": APPLOCK_APPS,
  "utility-crypto": APPLOCK_APPS,
  "utility-voice-android": APPLOCK_APPS,
};

/** Workflows whose file is not named after the standalone module they build. */
const WORKFLOW_MODULES = { "applock-android": "utility-applock-android", "app-update-ui": "utility-app-update-ui", "voice-android": "utility-voice-android" };

export const REPO_ROOT = resolve(dirname(fileURLToPath(import.meta.url)), "..", "..");

/**
 * The dependencies between the standalone Kotlin builds under `root`/kotlin (those an app includes), read
 * from their build files by typescript/tools/module-graph.mjs: what one ships through another, as
 * production and build-tool edges. A module needed only by another's tests does not carry a change to the
 * apps. Returns a Map from each module to the set of standalone modules it needs.
 */
export function moduleGraph(root = REPO_ROOT, kinds = SHIPPED) {
  return standaloneGraph(edgesAt(root), kinds);
}

/** The same graph as it stands at a git revision (a tag), so a historical tag is judged by its own build files. */
export function moduleGraphAtRev(cwd, rev, kinds = SHIPPED) {
  return standaloneGraph(edgesAtRev(cwd, rev), kinds);
}

function standaloneGraph(edges, kinds) {
  const only = edges.standalone;
  return new Map([...graphOf(edges, kinds)].filter(([m]) => only.has(m)).map(([m, deps]) => [m, new Set([...deps].filter((d) => only.has(d)))]));
}

export const dependants = dependantsOf;

/** The apps a change in one standalone module affects: its own and those of every module that needs it. */
export function appsForModule(module, graph) {
  const set = new Set(MODULE_APPS[module] ?? []);
  for (const d of dependants(module, graph)) for (const a of MODULE_APPS[d] ?? []) set.add(a);
  // A module nobody includes, directly or through another: be safe, tell every Kotlin app.
  return set.size ? ALL_APPS.filter((a) => set.has(a)) : KOTLIN_APPS;
}

/**
 * Maps a single changed path in ks-utility to the apps it can affect, or null for docs-only files
 * that affect no app's code or workflow. Unrecognized paths return ALL_APPS (safe fallback).
 * `graph` is the module graph of moduleGraph(): by default the one of this repository.
 */
export function appsForPath(rawPath, graph = moduleGraph()) {
  const p = rawPath.trim().replaceAll("\\", "/").replace(/^\.\//, "");
  if (!p) return null;
  // Documentation only: affects no app build or release.
  if (p.startsWith("specs/") || p.startsWith("docs/") || p.endsWith(".md")) return null;
  // A standalone Kotlin module (or its workflow): its apps, and the apps of every module that includes it.
  const inModule = /^kotlin\/([\w.-]+)\//.exec(p)?.[1];
  const byWorkflow = /^\.github\/workflows\/([\w.-]+)\.yml$/.exec(p)?.[1];
  const module = [inModule, WORKFLOW_MODULES[byWorkflow] ?? byWorkflow].find((m) => m && graph.has(m));
  if (module) return appsForModule(module, graph);
  // Kotlin standard-library helpers, desktop shrinking/CDS helpers, Kotlin release workflow.
  if (p.startsWith("kotlin/") || p === ".github/workflows/kotlin-app-release.yml") {
    return KOTLIN_APPS;
  }
  // Rust crate (used by Tauri apps and native Rust apps like Karya Code).
  if (p.startsWith("rust/")) {
    return [...TAURI_APPS, ...RUST_APPS];
  }
  // TypeScript library (shipped to Tauri apps), Tauri release workflows and caches.
  if (p.startsWith("typescript/src/") ||
      p.startsWith(".github/workflows/tauri-") || p.startsWith(".github/actions/tauri-")) {
    return TAURI_APPS;
  }
  // Shared language catalogue, release/check tools, bump workflow, or anything else: all apps.
  return ALL_APPS;
}

/**
 * Returns the deduplicated list of apps (in ALL_APPS order) affected by `paths`.
 * When `paths` is empty/null (diff unavailable), returns ALL_APPS so nothing is missed.
 * When every changed path is docs-only, returns [].
 */
export function affectedApps(paths, graph = moduleGraph()) {
  const list = (paths ?? []).map((s) => s.trim()).filter(Boolean);
  if (list.length === 0) return [...ALL_APPS];
  const set = new Set();
  for (const p of list) {
    const apps = appsForPath(p, graph);
    if (apps) for (const a of apps) set.add(a);
  }
  return ALL_APPS.filter((a) => set.has(a));
}

function main(argv) {
  const asJson = argv.includes("--json");
  const asReposJson = argv.includes("--repos-json");
  const raw = readFileSync(0, "utf8");
  const paths = raw.split(/\r?\n/).map((s) => s.trim()).filter(Boolean);
  const apps = affectedApps(paths);
  if (asReposJson) {
    console.log(JSON.stringify(Object.fromEntries(apps.map((app) => [app, repoFullName(app)]))));
  } else {
    console.log(asJson ? JSON.stringify(apps) : apps.join(" "));
  }
  return 0;
}

if (process.argv[1] && fileURLToPath(import.meta.url) === process.argv[1]) process.exit(main(process.argv.slice(2)));
