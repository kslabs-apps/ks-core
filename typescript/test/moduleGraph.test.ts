// The module graph with its edge kinds (typescript/tools/module-graph.mjs, AST-044) and what it routes.
import { test } from "node:test";
import assert from "node:assert/strict";
import { mkdirSync, mkdtempSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
// @ts-ignore: a plain JavaScript module
import { buildEdges, closure, dependantsOf, edgesAt, edgesInBuildFile, graphOf, includesInSettings, KINDS, SHIPPED } from "../tools/module-graph.mjs";
// @ts-ignore: a plain JavaScript module
import { affectedApps, ALL_APPS, KOTLIN_APPS, moduleGraph, PLAYBACK_APPS } from "../tools/affected-apps.mjs";
import { fileURLToPath } from "node:url";

const names = ["a", "b", "c", "d"];

// issue: KU-051
test("production, test and build-tool edges are told apart", () => {
  const build = `
    plugins { id("x") }
    dependencies {
      implementation("com.ks:a")
      api(project(":b"))
      testImplementation("com.ks:c:1.0")
      // implementation("com.ks:d") is commented out
    }
    buildscript { dependencies { classpath("com.ks:d") } }
    kotlin { sourceSets {
      val commonMain by getting { dependencies { implementation("com.ks:a") } }
      val desktopTest by getting { dependencies { implementation(project(":c")) } }
    } }
  `;
  const e = edgesInBuildFile(build, names);
  const kinds = (to: string) => new Set(e.filter((x: any) => x.to === to).map((x: any) => x.kind));
  assert.deepEqual(kinds("a"), new Set(["production"]));
  assert.deepEqual(kinds("b"), new Set(["production"]));
  assert.deepEqual(kinds("c"), new Set(["test"]), "a test configuration and a test source set");
  assert.deepEqual(kinds("d"), new Set(["build-tool"]), "the commented one is no edge");
  assert.deepEqual(includesInSettings('pluginManagement { includeBuild("../d") }\nincludeBuild("../a")\n', names), [{ to: "d", tool: true }, { to: "a", tool: false }]);
});

function repo(files: Record<string, string>) {
  const root = mkdtempSync(join(tmpdir(), "ks-mg-"));
  for (const [p, t] of Object.entries(files)) { mkdirSync(dirname(join(root, p)), { recursive: true }); writeFileSync(join(root, p), t); }
  return root;
}

// issue: KU-051
test("a module only another's tests need does not carry a change to the apps; one it ships does", () => {
  const root = repo({
    "kotlin/lib/settings.gradle.kts": "", "kotlin/lib/build.gradle.kts": "",
    "kotlin/kit/settings.gradle.kts": 'includeBuild("../lib")\n', "kotlin/kit/build.gradle.kts": 'dependencies { testImplementation("com.ks:lib") }\n',
    "kotlin/engine/settings.gradle.kts": 'includeBuild("../lib")\n', "kotlin/engine/build.gradle.kts": 'dependencies { implementation("com.ks:lib") }\n',
    "kotlin/tooling/settings.gradle.kts": 'pluginManagement { includeBuild("../lib") }\n', "kotlin/tooling/build.gradle.kts": "",
    "kotlin/wiring/settings.gradle.kts": 'includeBuild("../lib")\n', "kotlin/wiring/build.gradle.kts": "",
  });
  const edges = edgesAt(root);
  assert.deepEqual([...dependantsOf("lib", graphOf(edges, SHIPPED))].sort(), ["engine", "tooling", "wiring"], "kit is not among those that ship it");
  assert.deepEqual([...dependantsOf("lib", graphOf(edges, KINDS))].sort(), ["engine", "kit", "tooling", "wiring"], "CI runs kit's tests too");
  assert.deepEqual([...dependantsOf("lib", graphOf(edges, ["test"]))], ["kit"]);
  assert.deepEqual([...closure("engine", graphOf(edges, KINDS))], ["lib"]);
});

// issue: KU-051
test("a sample host is a harness: what it uses ships with nothing", () => {
  const edges = buildEdges(
    ["kotlin/eng/settings.gradle.kts", "kotlin/eng/build.gradle.kts", "kotlin/eng/sample-host/build.gradle.kts", "kotlin/util/build.gradle.kts"],
    (f: string) => (f.includes("sample-host") ? 'implementation("com.ks:util")' : ""),
  );
  assert.deepEqual([...edges.get("eng")!.get("util")!], ["test"]);
});

// issue: KU-051
test("the real graph: what each build ships, and what only its tests need", () => {
  const root = fileURLToPath(new URL("../../", import.meta.url));
  const edges = edgesAt(root);
  const shipped = graphOf(edges, SHIPPED);
  assert.deepEqual([...shipped.get("file-engine")], ["archive-engine"]);
  assert.deepEqual([...shipped.get("file-engine-android")], ["file-engine"]);
  assert.deepEqual([...shipped.get("playback-ui")], ["playback-engine"]);
  assert.deepEqual([...shipped.get("playback-engine")], ["media-core"], "the sample host's use of utility is not shipped");
  assert.deepEqual([...closure("file-engine-android", shipped)].sort(), ["archive-engine", "file-engine"]);
  assert.deepEqual([...edges.standalone].sort(), ["archive-engine", "build-logic", "file-engine", "file-engine-android", "media-core", "playback-engine", "playback-ui", "utility-app-update-ui", "utility-applock-android", "utility-crypto", "utility-voice-android"]);
  assert.deepEqual([...shipped.get("utility-applock-android")], [], "the app lock stands alone");
  assert.deepEqual([...shipped.get("utility-crypto")], [], "utility-crypto stands alone");
  assert.deepEqual([...shipped.get("utility-voice-android")], ["utility-voice"], "utility-voice-android builds on utility-voice");
});

// issue: KU-051
test("changes route to the apps through the graph: playback-ui alone never selects ZipExtractor", () => {
  assert.deepEqual(affectedApps(["kotlin/playback-ui/src/commonMain/A.kt"]), PLAYBACK_APPS);
  assert.ok(!affectedApps(["kotlin/playback-ui/src/A.kt"]).includes("ks-zipextractor"));
  assert.ok(!affectedApps(["kotlin/playback-engine/src/A.kt", "kotlin/media-core/src/B.kt"]).includes("ks-zipextractor"));
  assert.deepEqual(affectedApps(["kotlin/media-core/src/A.kt"]), PLAYBACK_APPS, "media-core reaches the apps through the playback engine");
  assert.deepEqual(affectedApps(["kotlin/file-engine-android/src/A.kt"]), ["ks-streamflix"]);
  assert.deepEqual(affectedApps(["kotlin/archive-engine/src/A.kt"]), ["ks-streamflix", "ks-zipextractor"], "the archive-to-file-engine edge is kept");
  // unknown changes keep broad coverage; the shared toolchain and root helpers reach every Kotlin app
  assert.deepEqual(affectedApps(["kotlin/gradle/libs.versions.toml"]), KOTLIN_APPS);
  assert.deepEqual(affectedApps(["kotlin/utility-json/src/A.kt"]), KOTLIN_APPS);
  assert.deepEqual(affectedApps(["mystery/file.bin"]), ALL_APPS);
  assert.deepEqual(affectedApps(["package-lock.json"]), ALL_APPS);
  assert.deepEqual(affectedApps(["rust/Cargo.lock"]), ["ks-download-manager", "ks-forge", "ks-code"]);
});

// issue: KU-051
test("a test-only edge does not notify the apps of the module that only tests with it", () => {
  const root = repo({
    "kotlin/lib/settings.gradle.kts": "", "kotlin/lib/build.gradle.kts": "",
    "kotlin/playback-engine/settings.gradle.kts": 'includeBuild("../lib")\n', "kotlin/playback-engine/build.gradle.kts": 'dependencies { testImplementation("com.ks:lib") }\n',
  });
  // lib is needed only by playback-engine's tests: its change notifies nobody through playback-engine
  assert.deepEqual(affectedApps(["kotlin/lib/A.kt"], moduleGraph(root)), KOTLIN_APPS, "no app takes it: every Kotlin app, to be safe");
});
