#!/usr/bin/env node
// Registry-driven `ks-core` pin bumper across KS-Suite apps (Spec 82 §1C).
//
// Usage:
//   node typescript/tools/suite-bump.mjs --tag vX.Y.Z [--state active|all] [--root <KS-Suite>]
//     [--dry-run] [--push-prs]
//
// Pure Node stdlib. Never pushes or creates PRs unless `--push-prs` is passed explicitly.
// Never uses AI attribution lines; commits strictly as Kumar Sumit <coding.kumarsumit@gmail.com>.

import { execFileSync } from "node:child_process";
import { existsSync, readFileSync, writeFileSync } from "node:fs";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";
import { GIT_OID_PREFIX_SRC } from "./git-oid.mjs";

const CANONICAL_URL = "https://github.com/kslabs-apps/ks-core";
const CANONICAL_GIT_URL = `${CANONICAL_URL}.git`;
const TAG_RE = /^v\d+\.\d+\.\d+$/;
const HERE = dirname(fileURLToPath(import.meta.url));
const SUITE_CHECK = join(HERE, "suite-check.mjs");

export function parseArgs(argv) {
  const opts = {
    tag: "",
    state: "active",
    root: "",
    dryRun: false,
    pushPrs: false,
  };
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    if (a === "--tag" && argv[i + 1]) opts.tag = argv[++i];
    else if (a === "--state" && argv[i + 1]) opts.state = argv[++i];
    else if (a === "--root" && argv[i + 1]) opts.root = resolve(argv[++i]);
    else if (a === "--dry-run") opts.dryRun = true;
    else if (a === "--push-prs") opts.pushPrs = true;
    else throw new Error(`unknown argument: ${a}`);
  }
  if (!TAG_RE.test(opts.tag)) throw new Error(`--tag must match vX.Y.Z (got ${JSON.stringify(opts.tag)})`);
  if (opts.state !== "active" && opts.state !== "all") {
    throw new Error(`--state must be "active" or "all" (got ${JSON.stringify(opts.state)})`);
  }
  return opts;
}

const KS_CRATE_RE = /\b(?:ks-(?:core|utility|file-index))\b/;
const KS_URL_LINE_RE = /https:\/\/github\.com\/(?:kumasumit|kslabs-apps)\/ks-(?:core|utility)(?:\.git)?(?=")/;
const CARGO_DEP_SUBTABLE_RE = /^\s*\[\s*(?:workspace\.)?(?:target\.[^[\]]+\.)?(?:dependencies|dev-dependencies|build-dependencies)\.(?:"([^"]+)"|'([^']+)'|([\w-]+))\s*\]\s*(?:#.*)?$/;
const NPM_PIN_RE = new RegExp(`("(ks-(?:core|utility))"\\s*:\\s*"git\\+https:\\/\\/github\\.com\\/(?:kumasumit|kslabs-apps)\\/ks-(?:core|utility)(?:\\.git)?#)(?:v\\d+\\.\\d+\\.\\d+|${GIT_OID_PREFIX_SRC})(")`, "g");
const CARGO_SUBTABLE_PIN_RE = new RegExp(`^(\\s*)(?:tag|rev)(\\s*=\\s*")(?:v\\d+\\.\\d+\\.\\d+|${GIT_OID_PREFIX_SRC})(")`);
const CARGO_INLINE_PIN_RE = new RegExp(`^([^\\n]*\\b(?:tag|rev)\\s*=\\s*")(?:v\\d+\\.\\d+\\.\\d+|${GIT_OID_PREFIX_SRC})(")`);

/** Updates a `package.json` or `Cargo.toml` text to canonical `ks-core` URL and `tag`. */
export function rewriteManifestPin(text, fileName, tag) {
  if (fileName.endsWith("package.json")) {
    return text.replace(
      NPM_PIN_RE,
      (_m, _pre, depKey, end) => `"${depKey}": "git+${CANONICAL_GIT_URL}#${tag}${end}`,
    );
  }
  if (fileName.endsWith("Cargo.toml")) {
    const canonicalized = text.replace(
      /(https:\/\/github\.com\/)(?:kumasumit|kslabs-apps)\/ks-(?:core|utility)(?:\.git)?(?=")/g,
      CANONICAL_URL,
    );
    const lines = canonicalized.split(/\r?\n/);
    const eol = canonicalized.includes("\r\n") ? "\r\n" : "\n";
    let inKsSubtable = false;
    // Pre-scan subtable bodies so `tag`/`rev` before `git = ".../ks-core"` is also rewritten.
    const tableIsKs = new Map();
    let curHeader = -1;
    let curKey = "";
    let curBody = "";
    const finishTable = () => {
      if (curHeader >= 0) {
        tableIsKs.set(
          curHeader,
          curKey === "ks-utility" || curKey === "ks-file-index" || curKey === "ks-core" || KS_URL_LINE_RE.test(curBody),
        );
      }
      curHeader = -1;
      curKey = "";
      curBody = "";
    };
    for (let i = 0; i < lines.length; i++) {
      const line = lines[i];
      if (/^\s*\[/.test(line)) {
        finishTable();
        const m = CARGO_DEP_SUBTABLE_RE.exec(line);
        if (m) {
          curHeader = i;
          curKey = m[1] ?? m[2] ?? m[3];
        }
      } else if (curHeader >= 0) {
        curBody += `${line}\n`;
      }
    }
    finishTable();

    for (let i = 0; i < lines.length; i++) {
      const line = lines[i];
      if (/^\s*\[/.test(line)) {
        inKsSubtable = Boolean(tableIsKs.get(i));
        continue;
      }
      if (inKsSubtable) {
        lines[i] = line.replace(
          CARGO_SUBTABLE_PIN_RE,
          `$1tag$2${tag}$3`,
        );
      } else if (KS_CRATE_RE.test(line) || KS_URL_LINE_RE.test(line)) {
        lines[i] = line.replace(
          CARGO_INLINE_PIN_RE,
          (_m, pre, end) => `${pre.replace(/\brev(\s*=\s*")$/, "tag$1")}${tag}${end}`,
        );
      }
    }
    return lines.join(eol);
  }
  return text;
}

/** Collects Cargo package names pinned to `ks-core` / `ks-utility` in a `Cargo.toml` text. */
export function cargoKsPackages(text) {
  const pkgs = new Set();
  const field = (body, k) => new RegExp(`\\b${k}\\s*=\\s*"([^"]+)"`).exec(body)?.[1];
  const lines = text.split(/\r?\n/);
  let subKey = null;
  let subBody = "";
  const flush = () => {
    if (subKey !== null) {
      const pkg = field(subBody, "package");
      if (subKey === "ks-utility" || subKey === "ks-file-index" || pkg === "ks-utility" || pkg === "ks-file-index" || KS_URL_LINE_RE.test(subBody)) {
        pkgs.add(pkg ?? subKey);
      }
      subKey = null;
      subBody = "";
    }
  };
  for (const line of lines) {
    if (/^\s*\[/.test(line)) {
      flush();
      const m = CARGO_DEP_SUBTABLE_RE.exec(line);
      if (m) subKey = m[1] ?? m[2] ?? m[3];
      continue;
    }
    if (subKey !== null) { subBody += `${line}\n`; continue; }
    const m = /^\s*("?[\w-]+"?|'[\w-]+')\s*=\s*(.+)$/.exec(line);
    if (!m) continue;
    const key = m[1].replace(/^["']|["']$/g, "");
    const rhs = m[2];
    const pkg = field(rhs, "package");
    if (/\bworkspace\s*=\s*true\b/.test(rhs)) continue;
    if (key === "ks-utility" || key === "ks-file-index" || pkg === "ks-utility" || pkg === "ks-file-index" || KS_URL_LINE_RE.test(rhs)) {
      pkgs.add(pkg ?? key);
    }
  }
  flush();
  return [...pkgs];
}

/** Filters `suite-registry.json` apps according to `--state`. */
export function selectApps(registry, state = "active") {
  const apps = Array.isArray(registry?.apps) ? registry.apps : [];
  if (state === "all") return apps;
  return apps.filter((a) => a.state === "active");
}

function defaultRoot() {
  // Expected layout: KS-Suite/ks-utility/typescript/tools/suite-bump.mjs
  const candidate = resolve(HERE, "..", "..", "..");
  if (existsSync(join(candidate, "suite-registry.json"))) return candidate;
  return process.cwd();
}

function git(dir, args, exec = execFileSync) {
  return String(exec("git", ["-C", dir, ...args], { encoding: "utf8" })).trim();
}

export function bumpApp({
  app,
  rootDir,
  tag,
  tagSha,
  dryRun = false,
  pushPrs = false,
  exec = execFileSync,
}) {
  const appDir = join(rootDir, app.dir || app.id);
  if (!existsSync(appDir)) return { id: app.id, status: "skipped", reason: "not-cloned" };
  const branch = git(appDir, ["rev-parse", "--abbrev-ref", "HEAD"], exec);
  const dirty = git(appDir, ["status", "--porcelain"], exec);
  if (branch !== "main" || dirty) {
    return { id: app.id, status: "skipped", reason: `checkout not clean main (${branch}${dirty ? ", dirty" : ""})` };
  }
  const changed = [];
  if (existsSync(join(appDir, "ks-utility"))) {
    const gmPath = join(appDir, ".gitmodules");
    if (existsSync(gmPath)) {
      const gmBefore = readFileSync(gmPath, "utf8");
      const gmAfter = gmBefore.replace(
        /(url\s*=\s*)https:\/\/github\.com\/(?:kumasumit|kslabs-apps)\/ks-(?:core|utility)(?:\.git)?\/?/g,
        `$1${CANONICAL_GIT_URL}`,
      );
      if (gmAfter !== gmBefore) {
        changed.push(".gitmodules");
        if (!dryRun) writeFileSync(gmPath, gmAfter, "utf8");
      }
    }
    const cur = git(appDir, ["ls-tree", "HEAD", "ks-utility"], exec).split(/\s+/)[2] || "";
    if (cur !== tagSha) {
      changed.push(`submodule ks-utility ${cur.slice(0, 10)} -> ${tagSha.slice(0, 10)}`);
      if (!dryRun) {
        exec("git", ["-C", join(appDir, "ks-utility"), "fetch", "-q", "--tags", "origin"], { stdio: "inherit" });
        exec("git", ["-C", join(appDir, "ks-utility"), "checkout", "-q", `refs/tags/${tag}`], { stdio: "inherit" });
        exec("git", ["-C", appDir, "add", "ks-utility"], { stdio: "inherit" });
      }
    }
  }
  const tracked = git(appDir, ["ls-files", "*package.json", "*Cargo.toml"], exec)
    .split(/\r?\n/)
    .filter(Boolean);
  const pkgDirs = new Set();
  const cargoDirs = new Set();
  for (const rel of tracked) {
    const fp = join(appDir, rel);
    const before = readFileSync(fp, "utf8");
    const after = rewriteManifestPin(before, rel, tag);
    if (after !== before) {
      changed.push(rel);
      if (!dryRun) {
        writeFileSync(fp, after, "utf8");
        if (rel.endsWith("package.json")) pkgDirs.add(dirname(fp));
        if (rel.endsWith("Cargo.toml")) cargoDirs.add(dirname(fp));
      }
    }
  }
  if (changed.length === 0) return { id: app.id, status: "up-to-date", changed };
  if (dryRun) return { id: app.id, status: "would-bump", changed };

  for (const dir of pkgDirs) {
    if (existsSync(join(dir, "package-lock.json"))) {
      exec("npm", ["install", "--package-lock-only", "--ignore-scripts"], { cwd: dir, stdio: "inherit" });
      changed.push("package-lock.json");
    }
  }
  const cargoLockPkgs = new Map();
  for (const dir of cargoDirs) {
    let cur = dir;
    while (true) {
      if (existsSync(join(cur, "Cargo.lock"))) {
        if (!cargoLockPkgs.has(cur)) cargoLockPkgs.set(cur, new Set());
        break;
      }
      if (cur === appDir) break;
      const parent = dirname(cur);
      if (parent === cur) break;
      cur = parent;
    }
  }
  for (const rel of tracked) {
    if (!rel.endsWith("Cargo.toml")) continue;
    const fp = join(appDir, rel);
    const pkgs = cargoKsPackages(readFileSync(fp, "utf8"));
    let cur = dirname(fp);
    while (true) {
      if (cargoLockPkgs.has(cur)) {
        for (const p of pkgs) cargoLockPkgs.get(cur).add(p);
        break;
      }
      if (cur === appDir) break;
      const parent = dirname(cur);
      if (parent === cur) break;
      cur = parent;
    }
  }
  for (const [dir, pkgs] of cargoLockPkgs) {
    const targets = pkgs.size > 0 ? [...pkgs].sort() : ["ks-utility"];
    const args = ["update", ...targets.flatMap((p) => ["-p", p])];
    exec("cargo", args, { cwd: dir, stdio: "inherit" });
    changed.push("Cargo.lock");
  }

  // Commit onto `feat/ks-utility` before running `suite-check.mjs` so `pin-check.mjs` reads the
  // bumped `HEAD` gitlink (not the pre-bump `main` `HEAD`). Revert back to `main` if check fails.
  const prevBranch = branch;
  exec("git", ["-C", appDir, "checkout", "-B", "feat/ks-utility"], { stdio: "inherit" });
  exec("git", ["-C", appDir, "add", "-A"], { stdio: "inherit" });
  exec("git", [
    "-C", appDir,
    "-c", "user.name=Kumar Sumit",
    "-c", "user.email=coding.kumarsumit@gmail.com",
    "commit", "-m", `chore: move ks-core to ${tag}`,
  ], { stdio: "inherit" });

  try {
    exec(process.execPath, [SUITE_CHECK, appDir, "--newest", tag, "--newest-commit", tagSha, "--require-submodule"], {
      stdio: "pipe",
      encoding: "utf8",
    });
  } catch (e) {
    exec("git", ["-C", appDir, "checkout", prevBranch], { stdio: "inherit" });
    if (existsSync(join(appDir, "ks-utility"))) {
      exec("git", ["-C", appDir, "submodule", "update", "--", "ks-utility"], { stdio: "inherit" });
    }
    return { id: app.id, status: "check-failed", changed, reason: `${e.stdout ?? ""}${e.stderr ?? ""}`.trim() };
  }
  if (!pushPrs) return { id: app.id, status: "bumped-local", changed };

  exec("git", ["-C", appDir, "push", "-u", "origin", "feat/ks-utility", "--force-with-lease"], { stdio: "inherit" });
  const existing = String(exec("gh", [
    "pr", "list", "--repo", app.repo, "--head", "feat/ks-utility", "--state", "open", "--json", "number", "--jq", ".[0].number // empty",
  ], { encoding: "utf8" })).trim();
  if (existing) {
    return { id: app.id, status: "pr-updated", changed, pr: Number(existing) };
  }
  exec("gh", [
    "pr", "create",
    "--repo", app.repo,
    "--base", "main",
    "--head", "feat/ks-utility",
    "--title", `chore: move ks-core to ${tag}`,
    "--body", `Moves \`ks-core\` pin to \`${tag}\` (\`${tagSha.slice(0, 10)}\`).`,
  ], { stdio: "inherit" });
  return { id: app.id, status: "pr-opened", changed };
}

function main(argv) {
  const opts = parseArgs(argv);
  const rootDir = opts.root || defaultRoot();
  const registryPath = join(rootDir, "suite-registry.json");
  const registry = JSON.parse(readFileSync(registryPath, "utf8"));
  const utilDir = join(rootDir, "ks-utility");
  const tagSha = git(utilDir, ["rev-parse", `refs/tags/${opts.tag}^{commit}`]);
  const apps = selectApps(registry, opts.state);
  const results = apps.map((app) => bumpApp({
    app,
    rootDir,
    tag: opts.tag,
    tagSha,
    dryRun: opts.dryRun,
    pushPrs: opts.pushPrs,
  }));
  for (const r of results) {
    console.log(`${r.id}: ${r.status}${r.reason ? ` (${r.reason})` : ""}${r.changed?.length ? ` [${r.changed.join(", ")}]` : ""}`);
  }
  return results.some((r) => r.status === "check-failed") ? 1 : 0;
}

if (import.meta.url === pathToFileURL(process.argv[1] ?? "").href) {
  try {
    process.exit(main(process.argv.slice(2)));
  } catch (e) {
    console.error(`suite-bump: ${e.message}`);
    process.exit(1);
  }
}
