// The dependency graph of ks-utility's Kotlin modules, read from their build files and kept by edge
// kind (AST-044, KU-051). One reader for the three places that route a change: the apps to notify
// (affected-apps.mjs), the CI jobs to run (ci-changes.mjs) and the capability rules (capability-check.mjs).
// Node's standard library and git only.
//
// Modules are the folders of kotlin/ that have a build.gradle.kts or settings.gradle.kts: the standalone
// builds an app includes (playback-engine, archive-engine, ...) and the subprojects of the root build
// (utility-json, ...). An edge is `from -> to` with a kind:
//
//   production   implementation / api / compileOnly / runtimeOnly of `project(":x")` or "com.ks:x" outside tests;
//                an `includeBuild("../x")` that no dependency line uses (the wiring alone is taken as production)
//   test         the same inside a test configuration or source set (testImplementation, desktopTest { ... }),
//                or anywhere in a sample-host folder (a harness, nothing in it ships)
//   build-tool   classpath("com.ks:x"), or an includeBuild inside pluginManagement { }
//
// A change to `to` can only change what `from` ships through production and build-tool edges; it can change
// what `from`'s tests do through test edges too.

import { spawnSync } from "node:child_process";
import { existsSync, readdirSync, readFileSync } from "node:fs";
import { join } from "node:path";

export const KINDS = ["production", "test", "build-tool"];
export const SHIPPED = ["production", "build-tool"];

const stripComments = (t) => t.replace(/\/\*[\s\S]*?\*\//g, "").replace(/^\s*\/\/.*$/gm, "").replace(/\s\/\/.*$/gm, "");

/** The block headers open at `index` of `line`, given those open before it (a block may open earlier on the same line). */
function openAt(stack, line, index) {
  const open = [...stack];
  for (let i = 0; i < index; i++) {
    if (line[i] === "{") open.push(line.slice(0, i));
    else if (line[i] === "}") open.pop();
  }
  return open;
}

/** The edges of one build file text: [{ to, kind }], `names` being every module of kotlin/. */
export function edgesInBuildFile(text, names) {
  const out = [];
  const stack = [];
  for (const line of stripComments(text).split("\n")) {
    for (const dep of line.matchAll(/\b([A-Za-z]\w*)\s*\(\s*(?:project\(\s*":([\w.-]+)"\s*\)|"com\.ks:([\w.-]+)(?::[^"]*)?")/g)) {
      const to = dep[2] ?? dep[3];
      if (!names.includes(to)) continue;
      const config = dep[1];
      const inTest = /^(test|androidTest|androidUnitTest|androidInstrumentedTest|desktopTest|integrationTest|testFixtures)/i.test(config) || openAt(stack, line, dep.index).some((h) => /\b\w*(Test|testFixtures)\b/.test(h));
      out.push({ to, kind: config === "classpath" ? "build-tool" : inTest ? "test" : "production", config, blocks: openAt(stack, line, dep.index).map((h) => h.trim()).filter(Boolean) });
    }
    for (const ch of line) {
      if (ch === "{") stack.push(line.slice(0, line.indexOf("{")));
      else if (ch === "}") stack.pop();
    }
  }
  return out;
}

/** The `includeBuild("../x")` of a settings text: [{ to, tool }], tool when inside pluginManagement { }. */
export function includesInSettings(text, names) {
  const out = [];
  const stack = [];
  for (const line of stripComments(text).split("\n")) {
    const m = /includeBuild\(\s*"\.\.\/([\w.-]+)"\s*\)/.exec(line);
    if (m && names.includes(m[1])) out.push({ to: m[1], tool: openAt(stack, line, m.index).some((h) => /pluginManagement/.test(h)) });
    for (const ch of line) {
      if (ch === "{") stack.push(line.slice(0, line.indexOf("{")));
      else if (ch === "}") stack.pop();
    }
  }
  return out;
}

/**
 * All edges: Map from each module to a Map from each module it needs to the Set of kinds.
 * `files` is every path of the repository under kotlin/ (relative to the root); `read(path)` its text.
 */
export function buildEdges(files, read) {
  const names = [...new Set(files.map((f) => /^kotlin\/([\w.-]+)\/(?:build|settings)\.gradle\.kts$/.exec(f)?.[1]).filter(Boolean))];
  const edges = new Map(names.map((n) => [n, new Map()]));
  const add = (from, to, kind) => {
    if (from === to) return;
    const m = edges.get(from);
    m.set(to, (m.get(to) ?? new Set()).add(kind));
  };
  for (const m of names) {
    const used = new Set();
    for (const f of files.filter((x) => x.startsWith(`kotlin/${m}/`) && x.endsWith("build.gradle.kts"))) {
      // A sample host is a harness to try the module by hand: nothing it uses ships.
      const sample = /\/sample-host\//.test(f);
      for (const e of edgesInBuildFile(read(f) ?? "", names)) { add(m, e.to, sample ? "test" : e.kind); used.add(e.to); }
    }
    const settings = `kotlin/${m}/settings.gradle.kts`;
    if (files.includes(settings)) {
      for (const e of includesInSettings(read(settings) ?? "", names)) {
        if (e.tool) add(m, e.to, "build-tool");
        else if (!used.has(e.to)) add(m, e.to, "production");
      }
    }
  }
  // The standalone builds (their own settings.gradle.kts), which apps include, apart from the root build's subprojects.
  edges.standalone = new Set(names.filter((n) => files.includes(`kotlin/${n}/settings.gradle.kts`)));
  return edges;
}

/** The edges of the working tree under `root`. */
export function edgesAt(root) {
  const base = join(root, "kotlin");
  const files = [];
  const walk = (dir, rel) => {
    let entries = [];
    try { entries = readdirSync(dir, { withFileTypes: true }); } catch { return; }
    for (const e of entries) {
      if (e.isDirectory()) { if (!["build", ".gradle", "node_modules", "src", "api", "native", "gradle"].includes(e.name)) walk(join(dir, e.name), `${rel}/${e.name}`); }
      else if (e.name.endsWith(".gradle.kts")) files.push(`${rel}/${e.name}`);
    }
  };
  if (existsSync(base)) walk(base, "kotlin");
  return buildEdges(files, (f) => { try { return readFileSync(join(root, f), "utf8"); } catch { return ""; } });
}

/** The edges at a git revision (a tag), read with git. */
export function edgesAtRev(cwd, rev) {
  const git = (...args) => spawnSync("git", args, { cwd, encoding: "utf8", maxBuffer: 1 << 26 });
  const files = git("ls-tree", "-r", "--name-only", rev, "--", "kotlin").stdout.split("\n").filter((f) => f.endsWith(".gradle.kts"));
  return buildEdges(files, (f) => git("show", `${rev}:${f}`).stdout);
}

/** A plain graph (Map from module to the Set of modules it needs) of the given kinds. */
export function graphOf(edges, kinds = SHIPPED) {
  return new Map([...edges].map(([from, tos]) => [from, new Set([...tos].filter(([, ks]) => kinds.some((k) => ks.has(k))).map(([to]) => to))]));
}

/** Every module `module` needs, directly or through others. */
export function closure(module, graph) {
  const found = new Set();
  const queue = [module];
  while (queue.length) for (const d of graph.get(queue.pop()) ?? []) if (!found.has(d)) { found.add(d); queue.push(d); }
  return found;
}

/** Every module that needs `module`, directly or through others. */
export function dependantsOf(module, graph) {
  const found = new Set();
  const queue = [module];
  while (queue.length) {
    const cur = queue.pop();
    for (const [m, deps] of graph) if (deps.has(cur) && !found.has(m)) { found.add(m); queue.push(m); }
  }
  return found;
}
