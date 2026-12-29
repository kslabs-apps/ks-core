#!/usr/bin/env node
// Several desktop apps in one release (specs/release-workflow.md, "Two desktop apps from one
// tag"): the `desktop-apps` input of kotlin-app-release.yml, and which app a release file is.
// Node's standard library only.
//
//   node desktop-apps.mjs <desktop-apps JSON>     checks it and prints it on one line

import { realpathSync } from "node:fs";
import { fileURLToPath } from "node:url";

const KEYS = ["name", "file-infix", "mac-module", "windows-module", "mac", "windows", "bundle-id", "former", "renamed-from", "own-files-since", "self-test", "self-test-app", "self-test-required"];
/** Words the file-name rules read as a platform, an architecture or a DEV build. */
const TAKEN = new Set(["macos", "windows", "android", "google", "googletv", "tv", "x64", "x86", "amd64", "intel", "arm64", "aarch64", "apple", "universal", "dev", "setup", "install"]);
const MODULE = /^(:[A-Za-z0-9_.-]+)+$/;

/** Parses and validates a single or comma-separated `renamed-from` product name list. */
export function parseRenamedFrom(value) {
  if (value === null || value === undefined) return [];
  let raw;
  if (Array.isArray(value)) {
    if (value.length === 0) throw new Error("renamed-from cannot be empty");
    raw = value;
  } else {
    if (typeof value !== "string" || /[|\r\n]/.test(value)) throw new Error("renamed-from is text without | or line breaks");
    raw = value.split(",");
  }
  const names = [];
  for (const item of raw) {
    if (typeof item !== "string" || /[|\r\n]/.test(item)) throw new Error("renamed-from is text without | or line breaks");
    const name = item.trim();
    if (!name) throw new Error("renamed-from cannot be empty or have an empty name");
    if (/\b(DEV|debug)\b/i.test(name)) throw new Error(`renamed-from "${name}" is a DEV name; give the production name`);
    names.push(name);
  }
  return names;
}

/** The apps of a `desktop-apps` value; throws with every reason it is not one. */
export function parseApps(text) {
  let apps;
  try { apps = JSON.parse(text); } catch (e) { throw new Error(`desktop-apps is not valid JSON: ${e.message}`); }
  if (!Array.isArray(apps) || apps.length < 2) throw new Error("desktop-apps lists two or more apps (one app uses mac-module and windows-module)");
  const problems = [];
  const seen = new Map();
  const unique = (what, value) => {
    const key = `${what} ${value}`;
    if (seen.has(key)) problems.push(`two apps have the ${what} "${value}"`);
    seen.set(key, true);
  };
  const out = apps.map((a, i) => {
    const app = { ...a, "file-infix": a?.["file-infix"] ?? "" };
    const who = typeof app.name === "string" && app.name ? app.name : `app ${i + 1}`;
    for (const k of Object.keys(app)) if (!KEYS.includes(k)) problems.push(`${who}: unknown field "${k}" (${KEYS.join(", ")})`);
    for (const k of KEYS) if (!["former", "self-test", "mac", "windows"].includes(k) && app[k] !== undefined && (typeof app[k] !== "string" || /[|\r\n]/.test(app[k]))) problems.push(`${who}: "${k}" is text without | or line breaks`);
    for (const k of ["mac", "windows"]) if (app[k] !== undefined && typeof app[k] !== "boolean") problems.push(`${who}: "${k}" is true or false`);
    if (typeof app.name !== "string" || !app.name.trim()) problems.push(`${who}: no name`);
    else if (/\bDEV\b/i.test(app.name)) problems.push(`${who}: give the production name; a DEV build adds " DEV" itself`);
    else unique("name", app.name);
    const infix = String(app["file-infix"]);
    if (infix && (!/^[a-z0-9]+(-[a-z0-9]+)*$/.test(infix) || infix.split("-").some((w) => TAKEN.has(w)))) problems.push(`${who}: file-infix "${infix}" is lower-case words that name no platform, architecture or DEV build`);
    unique("file-infix", infix);
    const hasMac = Boolean(app["mac-module"] || app.mac === true);
    const hasWindows = Boolean(app["windows-module"] || app.windows === true);
    if (!hasMac && !hasWindows) problems.push(`${who}: no mac-module and no windows-module`);
    for (const k of ["mac-module", "windows-module"]) {
      if (!app[k]) continue;
      if (!MODULE.test(app[k])) problems.push(`${who}: ${k} "${app[k]}" is not a Gradle module path like :desktop:mac`);
      unique(k, app[k]);
    }
    const id = app["bundle-id"];
    if (hasMac && !id) problems.push(`${who}: a macOS app needs its bundle-id`);
    if (id) {
      if (!/^com\.ks\.[a-z0-9.-]+$/.test(id) || /\.(dev|debug)$/.test(id)) problems.push(`${who}: bundle-id "${id}" is the production ID, com.ks.…`);
      unique("bundle-id", id);
    }
    if (app.former !== undefined && typeof app.former !== "boolean") problems.push(`${who}: "former" is true or false`);
    for (const k of ["renamed-from", "own-files-since"]) if (app[k] !== undefined && app.former !== true) problems.push(`${who}: "${k}" belongs to the former app only ("former": true)`);
    if (app["renamed-from"] !== undefined) {
      try { parseRenamedFrom(app["renamed-from"]); } catch (e) { problems.push(`${who}: ${e.message}`); }
    }
    if (app["own-files-since"] !== undefined && !/^(mac-|windows-)?v\d+\.\d+\.\d+$/.test(app["own-files-since"])) problems.push(`${who}: own-files-since is the tag of the first release whose copies take only their own file`);
    if (app["self-test"] !== undefined && typeof app["self-test"] !== "boolean") problems.push(`${who}: "self-test" is true or false`);
    for (const k of ["self-test-app", "self-test-required"]) if (app[k] !== undefined && app["self-test"] !== true) problems.push(`${who}: "${k}" belongs to a self-tested app only ("self-test": true)`);
    if (typeof app["self-test-app"] === "string" && !/^[a-z0-9][a-z0-9-]*$/.test(app["self-test-app"])) problems.push(`${who}: self-test-app "${app["self-test-app"]}" is lowercase letters, digits and -`);
    if (typeof app["self-test-required"] === "string" && !app["self-test-required"].trim()) problems.push(`${who}: self-test-required cannot be empty`);
    return app;
  });
  if (out.filter((a) => a.former === true).length > 1) problems.push('only one app can be "former", the one released before the repository had several');
  if (problems.length) throw new Error(problems.join("\n"));
  return out;
}

const desktopFile = (name) => /\.(dmg|msi|exe)$/i.test(name);

/** The infix of the app a desktop file is for: "" when it names none of the others. */
export function infixOf(name, apps) {
  const n = name.toLowerCase();
  const named = apps.map((a) => a["file-infix"]).filter(Boolean).sort((a, b) => b.length - a.length);
  return named.find((i) => n.includes(`-${i}-macos-`) || n.includes(`-${i}-windows-`)) ?? "";
}

/**
 * `release` with only `app`'s desktop files (other files stay). A release none of whose desktop
 * files carries an infix is one from before the repository had several apps: they are the former
 * app's.
 */
export function appRelease(release, apps, app) {
  const assets = release.assets ?? [];
  const several = assets.some((a) => desktopFile(a.name) && infixOf(a.name, apps) !== "");
  const mine = (name) => (several ? infixOf(name, apps) === app["file-infix"] : app.former === true);
  return { ...release, assets: assets.filter((a) => !desktopFile(a.name) || mine(a.name)) };
}

if (process.argv[1] && realpathSync(fileURLToPath(import.meta.url)) === realpathSync(process.argv[1])) {
  try {
    console.log(JSON.stringify(parseApps(process.argv[2] ?? "")));
  } catch (e) {
    for (const line of e.message.split("\n")) console.error(`::error::desktop-apps: ${line}`);
    process.exit(1);
  }
}
