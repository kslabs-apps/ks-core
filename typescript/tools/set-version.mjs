#!/usr/bin/env node
// Strict X.Y.Z release-version updater for Cargo workspaces and single-crate repos.
// Run only on a clean release checkout; repositories keep the placeholder 0.0.0.
//
//   node set-version.mjs <tag> [--root <dir>] [--crates c1,c2]
//
// Accepts vX.Y.Z, mac-vX.Y.Z, windows-vX.Y.Z, or plain X.Y.Z (strict: no leading zeros, no suffix).
// Validates every target file before writing any of them (atomic check-before-write).
import { existsSync, readFileSync, writeFileSync } from "node:fs";
import { dirname, join, resolve } from "node:path";
import { pathToFileURL } from "node:url";

const STRICT_VERSION = /^(?:0|[1-9]\d*)\.(?:0|[1-9]\d*)\.(?:0|[1-9]\d*)$/;
const RELEASE_TAG = /^(?:(?:mac|windows)-)?v((?:0|[1-9]\d*)\.(?:0|[1-9]\d*)\.(?:0|[1-9]\d*))$/;

export function versionOf(tag) {
  const input = typeof tag === "string" ? tag : "";
  const m = RELEASE_TAG.exec(input);
  if (m) return m[1];
  if (STRICT_VERSION.test(input)) return input;
  throw new Error(`"${input}" is not a strict release version or tag (vX.Y.Z, mac-vX.Y.Z, windows-vX.Y.Z, or X.Y.Z)`);
}

function escapeRegex(value) {
  return value.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
}

function discoverLockCrates(root, cargoTomlText) {
  const discovered = new Set();
  const pkgMatch = /^\[package\][\s\S]*?^name\s*=\s*"([^"]+)"/m.exec(cargoTomlText);
  if (pkgMatch) discovered.add(pkgMatch[1]);
  const wsMembers = /^\[workspace\][\s\S]*?^members\s*=\s*\[([\s\S]*?)\]/m.exec(cargoTomlText);
  if (wsMembers) {
    for (const m of wsMembers[1].matchAll(/"([^"]+)"/g)) {
      const memberToml = join(root, m[1], "Cargo.toml");
      if (!existsSync(memberToml)) continue;
      const text = readFileSync(memberToml, "utf8");
      const nameMatch = /^\[package\][\s\S]*?^name\s*=\s*"([^"]+)"/m.exec(text);
      const inherits = /^version\.workspace\s*=\s*true/m.test(text);
      if (nameMatch && inherits) discovered.add(nameMatch[1]);
    }
  }
  return [...discovered].sort();
}

export function setVersion(tag, root = process.cwd(), { crates = null, placeholder = "0.0.0" } = {}) {
  const version = versionOf(tag);
  const absRoot = resolve(root);
  const cargoTomlPath = join(absRoot, "Cargo.toml");
  const cargoLockPath = join(absRoot, "Cargo.lock");
  const placeholderRe = escapeRegex(placeholder);

  const cargoTomlOrig = readFileSync(cargoTomlPath, "utf8");
  const wsVersionRe = new RegExp(`^(\\[workspace\\.package\\]\\r?\\n(?:[^\\[\\r\\n]*\\r?\\n)*?version = ")${placeholderRe}(")`, "m");
  const pkgVersionRe = new RegExp(`^(\\[package\\]\\r?\\n(?:[^\\[\\r\\n]*\\r?\\n)*?version = ")${placeholderRe}(")`, "m");

  let cargoTomlNext = cargoTomlOrig;
  if (wsVersionRe.test(cargoTomlOrig)) {
    cargoTomlNext = cargoTomlOrig.replace(wsVersionRe, `$1${version}$2`);
  } else if (pkgVersionRe.test(cargoTomlOrig)) {
    cargoTomlNext = cargoTomlOrig.replace(pkgVersionRe, `$1${version}$2`);
  } else {
    throw new Error(`Cargo.toml: no placeholder ${placeholder} in [workspace.package] or [package]`);
  }

  const writes = [[cargoTomlPath, cargoTomlNext]];

  if (existsSync(cargoLockPath)) {
    const lockCrates = crates && crates.length ? crates : discoverLockCrates(absRoot, cargoTomlOrig);
    let lockNext = readFileSync(cargoLockPath, "utf8");
    for (const crateName of lockCrates) {
      const re = new RegExp(`^(name = "${escapeRegex(crateName)}"\\r?\\nversion = ")${placeholderRe}(")`, "m");
      if (!re.test(lockNext)) {
        throw new Error(`Cargo.lock: no placeholder ${placeholder} for crate "${crateName}"`);
      }
      lockNext = lockNext.replace(re, `$1${version}$2`);
    }
    writes.push([cargoLockPath, lockNext]);
  } else if (crates && crates.length) {
    throw new Error(`Cargo.lock: missing file at ${dirname(cargoLockPath)}`);
  }

  for (const [file, content] of writes) writeFileSync(file, content);
  return { version, files: writes.map(([file]) => file) };
}

export function parseCliArgs(argv) {
  let tag = null;
  let root = process.cwd();
  let crates = null;
  for (let i = 0; i < argv.length; i++) {
    const arg = argv[i];
    if (arg === "--root" && i + 1 < argv.length) root = resolve(argv[++i]);
    else if (arg === "--crates" && i + 1 < argv.length) crates = argv[++i].split(",").map((s) => s.trim()).filter(Boolean);
    else if (!tag) tag = arg;
    else throw new Error(`unexpected argument: ${arg}`);
  }
  return { tag, root, crates };
}

if (import.meta.url === pathToFileURL(process.argv[1] ?? "").href) {
  try {
    const { tag, root, crates } = parseCliArgs(process.argv.slice(2));
    if (!tag) {
      console.error("usage: node set-version.mjs <tag> [--root <dir>] [--crates c1,c2]");
      process.exitCode = 2;
    } else {
      const { version, files } = setVersion(tag, root, { crates });
      console.log(`version ${version} (${files.length} files updated)`);
    }
  } catch (e) {
    console.error(`set-version: ${e.message}`);
    process.exitCode = 1;
  }
}
