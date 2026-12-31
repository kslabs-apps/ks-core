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

/** Updates a `package.json` or `Cargo.toml` text to canonical `ks-core` URL and `tag`. */
export function rewriteManifestPin(text, fileName, tag) {
  if (fileName.endsWith("package.json")) {
    return text.replace(
      /("ks-(?:core|utility)"\s*:\s*"git\+https:\/\/github\.com\/(?:kumasumit|kslabs-apps)\/ks-(?:core|utility)(?:\.git)?#)(?:v\d+\.\d+\.\d+|[0-9a-f]{7,40})(")/g,
      (_m, _pre, end) => `"ks-utility": "git+${CANONICAL_GIT_URL}#${tag}${end}`,
    ).replace(
      /("ks-core"\s*:\s*"git\+https:\/\/github\.com\/(?:kumasumit|kslabs-apps)\/ks-(?:core|utility)(?:\.git)?#)(?:v\d+\.\d+\.\d+|[0-9a-f]{7,40})(")/g,
      (_m, _pre, end) => `"ks-core": "git+${CANONICAL_GIT_URL}#${tag}${end}`,
    );
  }
  if (fileName.endsWith("Cargo.toml")) {
    return text
      .replace(
        /(https:\/\/github\.com\/)(?:kumasumit|kslabs-apps)\/ks-(?:core|utility)(?:\.git)?(?=")/g,
        CANONICAL_URL,
      )
      .replace(
        /^([^\n]*ks-(?:core|utility)[^\n]*\b(?:tag|rev)\s*=\s*")(?:v\d+\.\d+\.\d+|[0-9a-f]{7,40})(")/gm,
        (_m, pre, end) => `${pre.replace(/\brev(\s*=\s*")$/, "tag$1")}${tag}${end}`,
      );
  }
  return text;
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
  for (const rel of tracked) {
    const fp = join(appDir, rel);
    const before = readFileSync(fp, "utf8");
    const after = rewriteManifestPin(before, rel, tag);
    if (after !== before) {
      changed.push(rel);
      if (!dryRun) writeFileSync(fp, after, "utf8");
    }
  }
  if (changed.length === 0) return { id: app.id, status: "up-to-date", changed };
  if (dryRun) return { id: app.id, status: "would-bump", changed };

  try {
    exec(process.execPath, [SUITE_CHECK, appDir, "--newest", tag, "--newest-commit", tagSha, "--require-submodule"], {
      stdio: "pipe",
      encoding: "utf8",
    });
  } catch (e) {
    return { id: app.id, status: "check-failed", changed, reason: `${e.stdout ?? ""}${e.stderr ?? ""}`.trim() };
  }
  if (!pushPrs) return { id: app.id, status: "bumped-local", changed };

  exec("git", ["-C", appDir, "checkout", "-B", "feat/ks-utility"], { stdio: "inherit" });
  exec("git", ["-C", appDir, "add", "-A"], { stdio: "inherit" });
  exec("git", [
    "-C", appDir,
    "-c", "user.name=Kumar Sumit",
    "-c", "user.email=coding.kumarsumit@gmail.com",
    "commit", "-m", `chore: move ks-core to ${tag}`,
  ], { stdio: "inherit" });
  exec("git", ["-C", appDir, "push", "-u", "origin", "feat/ks-utility", "--force-with-lease"], { stdio: "inherit" });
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
