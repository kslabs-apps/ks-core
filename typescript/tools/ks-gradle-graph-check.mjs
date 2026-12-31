#!/usr/bin/env node
// ks-gradle-graph-check: verifies Gradle module dependency architecture rules (Spec 84 §3.1.2).
// Pure Node.js standard library only.
//
// Enforces:
//   1. No plugin -> plugin production dependencies.
//   2. No impl -> impl production dependencies (use thin *-api / *:api contract modules).
//   3. Production dependency graph height <= maxHeight (default 5 edges).
//   4. No cycles in the production dependency graph.
//
// Usage:
//   node typescript/tools/ks-gradle-graph-check.mjs [repoDir] [--max-height 5] [--allow-impl-edge <from->to>] [--json]

import { existsSync, readdirSync, readFileSync } from "node:fs";
import { join, relative, resolve } from "node:path";
import { pathToFileURL } from "node:url";

export const DEFAULT_MAX_GRAPH_HEIGHT = 5;

const SKIP_DIRS = new Set([
  ".git",
  "build",
  ".gradle",
  "node_modules",
  "target",
  "dist",
  "graphify-out",
  "ks-utility",
  ".idea",
  ".kotlin",
  "src",
]);

const TEST_CONFIG_RE = /^(test|androidTest|androidUnitTest|androidInstrumentedTest|desktopTest|jvmTest|commonTest|iosTest|integrationTest|testFixtures)/i;
const TEST_BLOCK_RE = /\b\w*(?:Test|testFixtures)\b/;
const PROD_CONFIG_RE = /^(implementation|api|compileOnly|runtimeOnly)$/;

const stripComments = (text) =>
  text
    .replace(/\/\*[\s\S]*?\*\//g, "")
    .replace(/^\s*\/\/.*$/gm, "")
    .replace(/\s\/\/.*$/gm, "");

/** Tracks open block headers before `index` on `line`, extending `stack`. */
function openAt(stack, line, index) {
  const open = [...stack];
  for (let i = 0; i < index; i++) {
    if (line[i] === "{") open.push(line.slice(0, i));
    else if (line[i] === "}") open.pop();
  }
  return open;
}

/** Normalizes a Gradle project path to `:a:b` form. */
export function normalizeModulePath(modPath) {
  const cleaned = String(modPath || "").trim().replace(/^:+/, "").replace(/:+$/, "");
  return cleaned ? `:${cleaned}` : ":";
}

/** Classifies a Gradle module path into `plugin`, `api`, `testkit`, `app`, `impl`, or `lib`. */
export function classifyModule(modPath) {
  const mod = normalizeModulePath(modPath);
  if (/(?:^|:)(?:[\w.-]+-api|api)$/.test(mod)) return "api";
  if (/(?:^|:)(?:[\w.-]+-testkit|testkit|[\w.-]+-testing)$/.test(mod)) return "testkit";
  if (/(?:^|:)plugins?:[^:]+$/.test(mod) && !/-(?:api|testkit)$/.test(mod)) return "plugin";
  if (/^:(?:desktop|mobile|tv|app)(?::|$)/.test(mod)) return "app";
  if (/(?:^|:)(?:impl|[\w.-]+-impl|server)$/.test(mod)) return "impl";
  return "lib";
}

/** Extracts production `project(":...")` dependencies from a single `build.gradle.kts` text. */
export function parseProjectDeps(text) {
  const prod = [];
  const stack = [];
  for (const line of stripComments(text).split(/\r?\n/)) {
    for (const match of line.matchAll(/\b([A-Za-z]\w*)\s*\(\s*project\(\s*["'](:?[\w.:-]+)["']\s*\)\s*\)/g)) {
      const config = match[1];
      if (!PROD_CONFIG_RE.test(config)) continue;
      const open = openAt(stack, line, match.index);
      if (TEST_CONFIG_RE.test(config) || open.some((h) => TEST_BLOCK_RE.test(h))) continue;
      prod.push({ config, target: normalizeModulePath(match[2]) });
    }
    for (const ch of line) {
      if (ch === "{") stack.push(line.slice(0, line.indexOf("{")));
      else if (ch === "}") stack.pop();
    }
  }
  return prod;
}

/** Discovers Gradle modules and their production dependency edges under `repoDir`. */
export function parseGradleModules(repoDir) {
  const root = resolve(repoDir);
  const modules = new Map();

  const walk = (dir) => {
    let entries;
    try {
      entries = readdirSync(dir, { withFileTypes: true });
    } catch {
      return;
    }
    for (const entry of entries) {
      if (entry.isDirectory()) {
        if (!SKIP_DIRS.has(entry.name)) walk(join(dir, entry.name));
      } else if (entry.isFile() && entry.name === "build.gradle.kts") {
        const relDir = relative(root, dir).replaceAll("\\", "/");
        if (!relDir) continue;
        const modPath = normalizeModulePath(relDir.split("/").join(":"));
        const text = readFileSync(join(dir, entry.name), "utf8");
        const deps = new Set(parseProjectDeps(text).map((d) => d.target).filter((t) => t !== modPath));
        modules.set(modPath, deps);
      }
    }
  };

  if (existsSync(root)) walk(root);
  return modules;
}

/**
 * Computes longest directed path height (edge count) and detects cycles in `graph` (`Map<string, Set<string>>`).
 * Only follows edges whose targets exist in `graph`.
 */
export function analyzeGradleGraph(graph) {
  const cycles = [];
  const memo = new Map(); // node -> { height, chain }
  const visiting = new Set();
  const stack = [];

  const dfs = (node) => {
    if (memo.has(node)) return memo.get(node);
    if (visiting.has(node)) {
      const idx = stack.indexOf(node);
      cycles.push([...stack.slice(idx), node]);
      return { height: 0, chain: [node], cyclic: true };
    }
    visiting.add(node);
    stack.push(node);

    let best = { height: 0, chain: [node], cyclic: false };
    const deps = graph.get(node) ?? new Set();
    for (const dep of deps) {
      if (!graph.has(dep)) continue;
      const sub = dfs(dep);
      if (sub.cyclic) continue;
      const candidateHeight = 1 + sub.height;
      if (candidateHeight > best.height) {
        best = { height: candidateHeight, chain: [node, ...sub.chain], cyclic: false };
      }
    }

    stack.pop();
    visiting.delete(node);
    if (!cycles.some((c) => c.includes(node))) {
      memo.set(node, best);
    }
    return best;
  };

  let maxHeight = 0;
  let longestChain = [];
  for (const node of [...graph.keys()].sort()) {
    const res = dfs(node);
    if (!res.cyclic && res.height > maxHeight) {
      maxHeight = res.height;
      longestChain = res.chain;
    }
  }

  return { maxHeight, longestChain, cycles };
}

/**
 * Validates a Gradle dependency graph against Spec 84 §3.1.2 rules.
 * `graph`: `Map<string, Set<string>>` mapping normalized module path -> set of production deps.
 */
export function checkGradleGraph(graph, { maxHeight = DEFAULT_MAX_GRAPH_HEIGHT, allowImplEdges = [] } = {}) {
  const allowed = new Set(allowImplEdges);
  const violations = [];
  const kinds = new Map();
  for (const mod of graph.keys()) {
    kinds.set(mod, classifyModule(mod));
  }

  for (const [from, deps] of [...graph.entries()].sort((a, b) => a[0].localeCompare(b[0]))) {
    const fromKind = kinds.get(from);
    for (const to of [...deps].sort()) {
      const toKind = kinds.get(to) ?? classifyModule(to);
      const edgeKey = `${from}->${to}`;
      if (fromKind === "plugin" && toKind === "plugin") {
        violations.push({
          rule: "no-plugin-to-plugin",
          from,
          to,
          message: `plugin ${from} depends on plugin ${to}; extract shared contracts into a *-api module`,
        });
      }
      if ((fromKind === "impl" || fromKind === "plugin") && toKind === "impl" && !allowed.has(edgeKey)) {
        violations.push({
          rule: "no-impl-to-impl",
          from,
          to,
          message: `${fromKind} module ${from} depends on impl module ${to}; depend on a thin *-api module instead`,
        });
      }
    }
  }

  const { maxHeight: height, longestChain, cycles } = analyzeGradleGraph(graph);
  for (const cycle of cycles) {
    violations.push({
      rule: "no-cycle",
      from: cycle[0],
      to: cycle[cycle.length - 1],
      cycle,
      message: `dependency cycle detected: ${cycle.join(" -> ")}`,
    });
  }
  if (height > maxHeight) {
    violations.push({
      rule: "max-graph-height",
      height,
      maxHeight,
      chain: longestChain,
      message: `production dependency graph height is ${height} (> max ${maxHeight}): ${longestChain.join(" -> ")}`,
    });
  }

  return {
    ok: violations.length === 0,
    moduleCount: graph.size,
    edgeCount: [...graph.values()].reduce((sum, s) => sum + s.size, 0),
    maxHeight: height,
    maxAllowedHeight: maxHeight,
    longestChain,
    cycles,
    violations,
  };
}

function parseArgs(argv) {
  const opts = {
    repoDir: ".",
    maxHeight: DEFAULT_MAX_GRAPH_HEIGHT,
    allowImplEdges: [],
    json: false,
  };
  let positionalSeen = false;
  for (let i = 0; i < argv.length; i++) {
    const arg = argv[i];
    if (arg === "--max-height") {
      const val = Number(argv[++i]);
      if (!Number.isInteger(val) || val < 0) {
        throw new Error(`--max-height must be a non-negative integer`);
      }
      opts.maxHeight = val;
    } else if (arg === "--allow-impl-edge") {
      const val = argv[++i];
      if (!val || !val.includes("->")) {
        throw new Error(`--allow-impl-edge must be <from->to>`);
      }
      opts.allowImplEdges.push(val);
    } else if (arg === "--json") {
      opts.json = true;
    } else if (arg.startsWith("-")) {
      throw new Error(`unknown flag: ${arg}`);
    } else if (!positionalSeen) {
      opts.repoDir = arg;
      positionalSeen = true;
    } else {
      throw new Error(`unexpected argument: ${arg}`);
    }
  }
  return opts;
}

function main(argv) {
  let opts;
  try {
    opts = parseArgs(argv);
  } catch (err) {
    console.error(`ks-gradle-graph-check: ${err.message}`);
    console.error("usage: ks-gradle-graph-check.mjs [repoDir] [--max-height 5] [--allow-impl-edge <from->to>] [--json]");
    return 2;
  }

  const graph = parseGradleModules(opts.repoDir);
  const result = checkGradleGraph(graph, {
    maxHeight: opts.maxHeight,
    allowImplEdges: opts.allowImplEdges,
  });

  if (opts.json) {
    console.log(JSON.stringify(result, null, 2));
  } else if (result.ok) {
    console.log(
      `ks-gradle-graph-check: OK (${result.moduleCount} module(s), ${result.edgeCount} edge(s), height ${result.maxHeight}/${result.maxAllowedHeight}).`,
    );
  } else {
    for (const v of result.violations) {
      console.log(`::error::ks-gradle-graph-check [${v.rule}]: ${v.message}`);
    }
    console.log(
      `ks-gradle-graph-check: ${result.violations.length} violation(s) (${result.moduleCount} module(s), height ${result.maxHeight}/${result.maxAllowedHeight}).`,
    );
  }
  return result.ok ? 0 : 1;
}

if (process.argv[1] && pathToFileURL(process.argv[1]).href === import.meta.url) {
  process.exit(main(process.argv.slice(2)));
}
