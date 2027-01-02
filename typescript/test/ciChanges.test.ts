// Which tests ci.yml runs for a change (.github/ci-changes.sh).
import { test } from "node:test";
import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { fileURLToPath } from "node:url";
import { join } from "node:path";

const script = fileURLToPath(new URL("../../.github/ci-changes.sh", import.meta.url));
const run = (...files: string[]) => {
  const r = spawnSync("bash", [script], { input: files.map((f) => `${f}\n`).join(""), encoding: "utf8" });
  assert.equal(r.status, 0, r.stderr);
  return r.stdout.trim().split("\n");
};
const all = "kotlin=utility-json utility-app-update utility-lang utility-theme utility-pictures utility-selftest utility-sync utility-voice utility-journal utility";
// utility-theme needs no JSON reader: the graph (kotlin/utility-theme/build.gradle.kts) says so.
const json = "kotlin=utility-json utility-app-update utility-lang utility-journal utility";

test("a change runs its own tests, the modules that use it and the wrapper", () => {
  assert.deepEqual(run("kotlin/utility-app-update/src/main/kotlin/A.kt"), ["kotlin=utility-app-update utility", "rust=false", "typescript=false"]);
  assert.deepEqual(run("kotlin/utility-lang/build.gradle.kts"), ["kotlin=utility-lang utility", "rust=false", "typescript=false"]);
  assert.deepEqual(run("kotlin/utility-theme/src/main/kotlin/ThemeMode.kt"), ["kotlin=utility-theme utility", "rust=false", "typescript=false"]);
  assert.deepEqual(run("kotlin/utility-selftest/src/main/kotlin/A.kt"), ["kotlin=utility-selftest", "rust=false", "typescript=false"], "dev-only: not in the wrapper");
  assert.deepEqual(run("kotlin/utility-json/src/main/kotlin/Json.kt"), [json, "rust=false", "typescript=false"]);
  assert.deepEqual(run("kotlin/gradle/libs.versions.toml"), [all, "rust=false", "typescript=false"]);
  assert.deepEqual(run("rust/src/lib.rs", "specs/log.md"), ["kotlin=", "rust=true", "typescript=false"]);
  assert.deepEqual(run("lang/common/hi.json"), ["kotlin=utility-lang utility", "rust=false", "typescript=true"]);
  assert.deepEqual(run(".github/workflows/kotlin-app-release.yml"), ["kotlin=", "rust=false", "typescript=true"]);
  assert.deepEqual(run("kotlin/playback-engine/src/A.kt"), ["kotlin=", "rust=false", "typescript=false"]);
  assert.deepEqual(run("kotlin/file-engine/src/A.kt"), ["kotlin=", "rust=false", "typescript=false"]);
  assert.deepEqual(run(".github/workflows/ci.yml"), [all, "rust=true", "typescript=true"]);
});

// issue: KU-051
test("media-core and file-engine-android run their own workflows, not the root build's tests", () => {
  assert.deepEqual(run("kotlin/media-core/src/main/kotlin/A.kt"), ["kotlin=", "rust=false", "typescript=false"]);
  assert.deepEqual(run("kotlin/media-core/build.gradle.kts"), ["kotlin=", "rust=false", "typescript=false"]);
  // The fixture corpus and the shared probe results are read by the Rust media tests too.
  assert.deepEqual(run("kotlin/media-core/src/test/resources/probe-results/a.mkv.json"), ["kotlin=", "rust=true", "typescript=false"]);
  assert.deepEqual(run("kotlin/file-engine-android/src/main/kotlin/A.kt"), ["kotlin=", "rust=false", "typescript=false"]);
  assert.deepEqual(run("kotlin/utility-applock-android/src/main/kotlin/A.kt"), ["kotlin=", "rust=false", "typescript=false"]);
  assert.deepEqual(run("kotlin/utility-crypto/src/main/kotlin/A.kt"), ["kotlin=", "rust=false", "typescript=false"]);
  assert.deepEqual(run("kotlin/utility-voice-android/src/main/kotlin/A.kt"), ["kotlin=", "rust=false", "typescript=false"]);
  assert.deepEqual(run("kotlin/archive-engine/src/A.kt", "kotlin/playback-ui/src/B.kt"), ["kotlin=", "rust=false", "typescript=false"]);
});

// issue: KU-051
test("the root build itself, its toolchain and lock files route broadly; nothing else runs for documents", () => {
  assert.deepEqual(run("kotlin/settings.gradle.kts"), [all, "rust=false", "typescript=false"]);
  assert.deepEqual(run("kotlin/build.gradle.kts"), [all, "rust=false", "typescript=false"]);
  assert.deepEqual(run("kotlin/desktop/class-sharing.gradle.kts"), [all, "rust=false", "typescript=false"]);
  assert.deepEqual(run("rust/Cargo.lock"), ["kotlin=", "rust=true", "typescript=false"]);
  assert.deepEqual(run("package-lock.json"), ["kotlin=", "rust=false", "typescript=true"]);
  assert.deepEqual(run("specs/log.md", "README.md", "scripts/prepush.sh", "docs/x.png"), ["kotlin=", "rust=false", "typescript=false"]);
  assert.deepEqual(run("tools/media-fixtures/catalogue.json"), ["kotlin=", "rust=false", "typescript=false"]);
});

// issue: KU-051
test("a path nobody has named runs everything", () => {
  assert.deepEqual(run("some-new-folder/file.txt"), [all, "rust=true", "typescript=true"]);
  assert.deepEqual(run("Cargo.toml"), [all, "rust=true", "typescript=true"]);
  assert.deepEqual(run("specs/log.md", "mystery.bin"), [all, "rust=true", "typescript=true"]);
});

// issue: KU-051
test("the standalone builds' workflows watch every module they need, found in the build files", async () => {
  const { readFileSync, readdirSync } = await import("node:fs");
  // @ts-ignore: a plain JavaScript module
  const { edgesAt, graphOf, closure, KINDS } = await import("../tools/module-graph.mjs");
  const root = fileURLToPath(new URL("../../", import.meta.url));
  const edges = edgesAt(root);
  const graph = graphOf(edges, KINDS);
  const watched = new Map<string, Set<string>>(); // module -> modules its workflow watches
  const workflows = readdirSync(join(root, ".github/workflows")).filter((f) => ["app-update-ui", "applock-android", "archive-engine", "build-logic", "file-engine", "media-core", "playback-engine", "playback-ui", "utility-crypto", "voice-android"].includes(f.replace(/\.yml$/, "")));
  for (const w of workflows) {
    const text = readFileSync(join(root, ".github/workflows", w), "utf8");
    const paths = [...(/on:\s*push:[\s\S]*?paths: \[([^\]]*)\]/.exec(text)?.[1] ?? "").matchAll(/"kotlin\/([\w.-]+)\/\*\*"/g)].map((m) => m[1]);
    for (const m of paths) watched.set(m, new Set(paths));
  }
  for (const m of edges.standalone) {
    assert.ok(watched.has(m), `${m} has no workflow with a path filter`);
    for (const d of closure(m, graph)) if (edges.standalone.has(d)) assert.ok(watched.get(m)!.has(d), `the workflow of ${m} must also watch kotlin/${d}/, which ${m} needs`);
  }
});
