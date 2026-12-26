#!/usr/bin/env node
// Which of ci.yml's jobs a change needs (AST-044, KU-051): changed file paths on standard input, one per
// line; prints kotlin=<root modules>, rust=<true|false> and typescript=<true|false>. Called by
// .github/ci-changes.sh. Node's standard library only.
//
// The root Kotlin build's modules to test come from the build files (typescript/tools/module-graph.mjs):
// a change to a module runs its own tests and those of every module that needs it, through production,
// test and build-tool edges alike (a test dependency changes what the dependant's tests see). The
// standalone builds (playback-engine, playback-ui, media-core, archive-engine, file-engine,
// file-engine-android, utility-applock-android, utility-app-update-ui, utility-crypto) have workflows of their own with path filters, so they add no root module; a test
// (ciChanges.test.ts) keeps those filters equal to the resolved graphs. Documents and the like run
// nothing; a path nobody has named runs everything.

import { readFileSync } from "node:fs";
import { dirname, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { dependantsOf, edgesAt, graphOf, KINDS } from "./module-graph.mjs";

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), "..", "..");

/** Paths that change no build: documents, the developer's scripts, fixtures with their own workflow. */
const QUIET = /^(specs\/|docs\/|scripts\/|\.claude\/|tools\/media-fixtures\/|kotlin\/media-core\/src\/test\/resources\/fixtures\/)|\.md$|^(LICENSE|\.gitignore)$/;
/** Paths that change CI itself: everything runs. */
const CI_ITSELF = /^(\.github\/workflows\/ci\.yml|\.github\/ci-changes\.sh|typescript\/tools\/(ci-changes|module-graph)\.mjs)$/;

export function rootModules(root = ROOT) {
  const text = readFileSync(resolve(root, "kotlin/settings.gradle.kts"), "utf8");
  return [...(/\binclude\(([^)]*)\)/.exec(text)?.[1] ?? "").matchAll(/":([\w.-]+)"/g)].map((m) => m[1]);
}

/** { kotlin: [modules], rust, typescript } for the changed `paths`. */
export function ciChanges(paths, { root = ROOT, edges = edgesAt(root), roots = rootModules(root) } = {}) {
  const graph = graphOf(edges, KINDS);
  const standalone = edges.standalone;
  const modules = new Set();
  let rust = false, typescript = false;
  const everything = () => { roots.forEach((m) => modules.add(m)); rust = true; typescript = true; };
  const withDependants = (m) => { modules.add(m); for (const d of dependantsOf(m, graph)) if (roots.includes(d)) modules.add(d); };
  for (const raw of paths) {
    const f = raw.trim();
    if (!f) continue;
    const module = /^kotlin\/([\w.-]+)\//.exec(f)?.[1];
    if (CI_ITSELF.test(f)) everything();
    else if (QUIET.test(f)) continue;
    else if (/^kotlin\/utility-lang\/src\/test\/resources\//.test(f)) { withDependants("utility-lang"); typescript = true; } // shared with the TypeScript tests
    else if (/^kotlin\/media-core\/src\/test\/resources\//.test(f)) rust = true; // media-core's own workflow, plus the Rust media tests that read its corpus and results
    else if (module && standalone.has(module)) continue; // a workflow of its own
    else if (module && roots.includes(module)) withDependants(module);
    else if (f.startsWith("kotlin/")) roots.forEach((m) => modules.add(m)); // the root build itself, the shared toolchain
    else if (f.startsWith("rust/")) rust = true;
    else if (f.startsWith("lang/")) { withDependants("utility-lang"); typescript = true; } // the shared catalogue: both languages' tests read it
    else if (/^(typescript\/|package(-lock)?\.json$|\.github\/|specs\/hindi-style\.md$)/.test(f)) typescript = true;
    else everything(); // unknown: broad coverage
  }
  return { kotlin: roots.filter((m) => modules.has(m)), rust, typescript };
}

function main() {
  const paths = readFileSync(0, "utf8").split(/\r?\n/);
  const r = ciChanges(paths);
  console.log(`kotlin=${r.kotlin.join(" ")}\nrust=${r.rust}\ntypescript=${r.typescript}`);
  return 0;
}

if (process.argv[1] && fileURLToPath(import.meta.url) === process.argv[1]) process.exit(main());
