#!/usr/bin/env node
// Parameterized Cargo licence audit and third-party notices generator (D92 model).
//
//   node licences.mjs check [--root <dir>] [--allow-for <crate=LICENCE>]...
//   node licences.mjs notices <macos|windows> [--root <dir>] [--app-name <name>] [package]...
//
// Reads optional `<root>/ks-licences.json`:
//   { "appName": "My App", "packages": ["app-bin"], "allowFor": { "some-crate": "MPL-2.0" } }
import { execFileSync } from "node:child_process";
import { existsSync, readFileSync, readdirSync } from "node:fs";
import { dirname, join, resolve } from "node:path";
import { pathToFileURL } from "node:url";

export const TARGETS = {
  macos: "aarch64-apple-darwin",
  windows: "x86_64-pc-windows-msvc",
};

export const DEFAULT_ALLOWED = new Set([
  "0BSD",
  "Apache-2.0",
  "BSD-2-Clause",
  "BSD-3-Clause",
  "BSL-1.0",
  "CC0-1.0",
  "ISC",
  "MIT",
  "MIT-0",
  "Unicode-3.0",
  "Unlicense",
  "Zlib",
]);

/** Whether an SPDX licence expression can be satisfied with allowed licences. Legacy "/" means OR. */
export function allowed(expression, extra = null, allowedSet = DEFAULT_ALLOWED) {
  const words = (expression ?? "").replaceAll("/", " OR ").match(/[()]|[^\s()]+/g) ?? [];
  let at = 0;
  const any = () => {
    let ok = all();
    while (words[at] === "OR") {
      at++;
      const rhs = all();
      ok = ok || rhs;
    }
    return ok;
  };
  const all = () => {
    let ok = one();
    while (words[at] === "AND") {
      at++;
      const rhs = one();
      ok = ok && rhs;
    }
    return ok;
  };
  const one = () => {
    const word = words[at++];
    if (word === "(") {
      const ok = any();
      return words[at++] === ")" && ok;
    }
    if (words[at] === "WITH") {
      at += 2;
      return false;
    }
    const extras = Array.isArray(extra) ? extra : extra ? [extra] : [];
    return allowedSet.has(word) || extras.includes(word);
  };
  return words.length > 0 && any() && at === words.length;
}

export function loadConfig(root) {
  const file = join(root, "ks-licences.json");
  if (!existsSync(file)) return {};
  return JSON.parse(readFileSync(file, "utf8"));
}

function defaultExecCargo(root, args) {
  return execFileSync("cargo", args, { cwd: root, encoding: "utf8", maxBuffer: 256 << 20 });
}

function cratesFor(execCargo, edges, target, features = [], of = ["--workspace"]) {
  const lines = execCargo("tree", "--locked", ...of, "--edges", edges, "--target", target, "--prefix", "none", "--format", "{p}", ...features).split("\n");
  return new Set(
    lines
      .map((l) => /^(\S+) v(\S+)/.exec(l))
      .filter(Boolean)
      .map((m) => `${m[1]} ${m[2]}`),
  );
}

export function metadataArgs(target = null) {
  return ["metadata", "--locked", "--format-version", "1", ...(target ? ["--filter-platform", target] : [])];
}

function packagesMap(execCargo, target = null) {
  const meta = JSON.parse(execCargo(...metadataArgs(target)));
  return new Map(meta.packages.map((p) => [`${p.name} ${p.version}`, p]));
}

export function checkLicences({
  root = process.cwd(),
  allowFor = {},
  targets = Object.values(TARGETS),
  features = [],
  allowedSet = DEFAULT_ALLOWED,
  execCargo = (args0, ...rest) => defaultExecCargo(root, [args0, ...rest]),
  log = (msg) => console.log(msg),
  onError = (msg) => console.error(msg),
} = {}) {
  const cfg = loadConfig(root);
  const exceptions = { ...(cfg.allowFor ?? {}), ...allowFor };
  const known = packagesMap(execCargo);
  const gather = (edges) => new Set(targets.flatMap((t) => [...cratesFor(execCargo, edges, t, features)]));
  const without = (set, ...others) => [...set].filter((k) => !others.some((o) => o.has(k)));
  const shipped = gather("normal");
  const build = gather("normal,build");
  const tests = gather("normal,build,dev");
  let bad = 0;
  const groups = [
    ["shipped", [...shipped]],
    ["only for building", without(build, shipped)],
    ["only for tests", without(tests, build)],
  ];
  for (const [what, group] of groups) {
    const count = new Map();
    for (const key of group.sort()) {
      const pkg = known.get(key);
      if (!pkg) {
        bad++;
        onError(`::error::${key} (${what}): missing from cargo metadata`);
        continue;
      }
      count.set(pkg.license, (count.get(pkg.license) ?? 0) + 1);
      if (allowed(pkg.license, exceptions[pkg.name] ?? null, allowedSet)) continue;
      bad++;
      onError(`::error::${key} (${what}): the licence ${pkg.license ?? "is not stated"} is not allowed`);
    }
    const summary = [...count]
      .sort((a, b) => b[1] - a[1])
      .map(([l, n]) => `${n} ${l ?? "unknown"}`)
      .join(", ");
    log(`${group.length} crates ${what}: ${summary}`);
  }
  return bad === 0 ? 0 : 1;
}

export function generateNotices({
  root = process.cwd(),
  appName = null,
  packages = [],
  target,
  execCargo = (args0, ...rest) => defaultExecCargo(root, [args0, ...rest]),
} = {}) {
  if (!target) throw new Error("target triple is required");
  const cfg = loadConfig(root);
  const displayName = appName ?? cfg.appName ?? "This application";
  const of = packages.length ? packages : (cfg.packages ?? []);
  if (!of.length) throw new Error("at least one package is required (pass package names or set ks-licences.json packages)");
  const known = packagesMap(execCargo, target);
  const texts = new Map();
  const list = [];
  const tree = cratesFor(
    execCargo,
    "normal",
    target,
    [],
    of.flatMap((n) => ["--package", n]),
  );
  for (const key of [...tree].sort()) {
    const p = known.get(key);
    if (!p) continue;
    const folder = dirname(p.manifest_path);
    if (p.source == null && resolve(folder) !== resolve(root) && !of.includes(p.name)) {
      list.push(`${key}\n    Licence: ${p.license}`);
      continue;
    }
    list.push(`${key}\n    Licence: ${p.license}\n    Source: ${p.repository ?? `https://crates.io/crates/${p.name}`}`);
    if (!existsSync(folder)) continue;
    for (const file of readdirSync(folder).filter((f) => /^(licen[cs]e|copying|unlicense|notice)/i.test(f)).sort()) {
      let text;
      try {
        text = readFileSync(join(folder, file), "utf8").replaceAll("\r", "").trim();
      } catch {
        continue;
      }
      texts.set(text, [...(texts.get(text) ?? []), key]);
    }
  }
  const parts = [...texts].map(([text, owners]) => `${"=".repeat(80)}\n${owners.join(", ")}\n\n${text}\n`);
  return `${displayName} is made with the open source software listed here. Crates without a licence text of their own state their licence in the list; the texts of
these licences are below, with other crates.

${list.join("\n")}

${parts.join("\n")}`;
}

export function parseCliArgs(argv) {
  const opts = { command: null, system: null, root: process.cwd(), appName: null, allowFor: {}, packages: [] };
  const positional = [];
  for (let i = 0; i < argv.length; i++) {
    const arg = argv[i];
    if (arg === "--root" && i + 1 < argv.length) opts.root = resolve(argv[++i]);
    else if (arg === "--app-name" && i + 1 < argv.length) opts.appName = argv[++i];
    else if (arg === "--allow-for" && i + 1 < argv.length) {
      const pair = argv[++i];
      const eq = pair.indexOf("=");
      if (eq <= 0 || eq === pair.length - 1) throw new Error(`invalid --allow-for "${pair}", expected crate=LICENCE`);
      opts.allowFor[pair.slice(0, eq)] = pair.slice(eq + 1);
    } else positional.push(arg);
  }
  opts.command = positional[0] ?? null;
  if (opts.command === "notices") {
    opts.system = positional[1] ?? null;
    opts.packages = positional.slice(2);
  }
  return opts;
}

if (import.meta.url === pathToFileURL(process.argv[1] ?? "").href) {
  try {
    const opts = parseCliArgs(process.argv.slice(2));
    if (opts.command === "check") {
      process.exitCode = checkLicences({ root: opts.root, allowFor: opts.allowFor });
    } else if (opts.command === "notices" && TARGETS[opts.system]) {
      process.stdout.write(
        generateNotices({
          root: opts.root,
          appName: opts.appName,
          packages: opts.packages,
          target: TARGETS[opts.system],
        }),
      );
    } else {
      console.error("usage: node licences.mjs check [--root <dir>] [--allow-for <crate=LICENCE>]... | notices macos|windows [--root <dir>] [--app-name <name>] [package]...");
      process.exitCode = 2;
    }
  } catch (e) {
    console.error(`licences: ${e.message}`);
    process.exitCode = 1;
  }
}
