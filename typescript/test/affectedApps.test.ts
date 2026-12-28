// Path-aware selective app notification (typescript/tools/affected-apps.mjs and notify-apps.yml).
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { spawnSync } from "node:child_process";
// @ts-ignore: a plain JavaScript tool
import { affectedApps, ALL_APPS, APP_REPOS, APP_SLUGS, APPLOCK_APPS, UPDATE_UI_APPS, appsForModule, ARCHIVE_APPS, DEFAULT_OWNER, dependants, FILE_APPS, KOTLIN_APPS, moduleGraph, PLAYBACK_APPS, repoFullName, RUST_APPS, TAURI_APPS } from "../tools/affected-apps.mjs";
import { mkdirSync, mkdtempSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { fileURLToPath } from "node:url";

test("docs-only changes notify no app", () => {
  assert.deepEqual(affectedApps(["specs/log.md", "specs/release-workflow.md", "README.md", "docs/notes.txt"]), []);
});

test("playback-engine and playback-ui changes notify only playback apps", () => {
  assert.deepEqual(affectedApps(["kotlin/playback-engine/src/desktopMain/kotlin/A.kt"]), PLAYBACK_APPS);
  assert.deepEqual(affectedApps(["kotlin/playback-ui/src/commonMain/kotlin/B.kt"]), PLAYBACK_APPS);
  assert.deepEqual(affectedApps([".github/workflows/playback-engine.yml", "specs/log.md"]), PLAYBACK_APPS);
});

// issue: KU-048
test("media-core changes notify the playback apps, which take it through the playback engine", () => {
  assert.deepEqual(affectedApps(["kotlin/media-core/src/main/kotlin/com/ks/utility/media/MediaProbe.kt"]), PLAYBACK_APPS);
  assert.deepEqual(affectedApps([".github/workflows/media-core.yml", "specs/log.md"]), PLAYBACK_APPS);
});

// issue: KU-048
test("archive-engine changes notify ZipExtractor and StreamFlix, which takes it through file-engine", () => {
  assert.deepEqual(affectedApps(["kotlin/archive-engine/build.gradle.kts"]), ["ks-streamflix", "ks-zipextractor"]);
  assert.deepEqual(affectedApps(["kotlin/archive-engine/src/main/kotlin/A.kt", "specs/log.md"]), ["ks-streamflix", "ks-zipextractor"]);
  assert.deepEqual(affectedApps([".github/workflows/archive-engine.yml", "specs/log.md"]), ["ks-streamflix", "ks-zipextractor"]);
  assert.deepEqual(new Set(affectedApps(["kotlin/archive-engine/A.kt"])), new Set([...ARCHIVE_APPS, ...FILE_APPS]));
  assert.ok(KOTLIN_APPS.includes("ks-zipextractor"));
  assert.ok(ALL_APPS.includes("ks-zipextractor"));
});

// issue: KU-048
test("the module graph is read from the build files, not from a list", () => {
  const g = moduleGraph();
  assert.deepEqual([...g.get("file-engine")], ["archive-engine"], "file-engine includes archive-engine");
  assert.deepEqual([...g.get("playback-engine")], ["media-core"]);
  assert.ok(dependants("archive-engine", g).has("file-engine-android"), "and through file-engine, the Android renderer");
  assert.deepEqual(appsForModule("archive-engine", g), ["ks-streamflix", "ks-zipextractor"]);
  assert.deepEqual(appsForModule("media-core", g), PLAYBACK_APPS, "media-core has no app of its own: its dependants decide");
  // a new module that includes archive-engine is picked up without touching the tool
  const root = mkdtempSync(join(tmpdir(), "ks-aff-"));
  for (const [m, settings, build] of [
    ["lib-a", "", ""],
    ["lib-b", 'includeBuild("../lib-a")\n', ""],
    ["lib-c", "", 'implementation("com.ks:lib-b")\n// "com.ks:lib-z" in a comment\n'],
    ["lib-z", "", ""],
  ]) {
    mkdirSync(join(root, "kotlin", m), { recursive: true });
    writeFileSync(join(root, "kotlin", m, "settings.gradle.kts"), settings);
    writeFileSync(join(root, "kotlin", m, "build.gradle.kts"), build);
  }
  const synthetic = moduleGraph(root);
  assert.deepEqual([...dependants("lib-a", synthetic)].sort(), ["lib-b", "lib-c"]);
  assert.deepEqual([...dependants("lib-z", synthetic)], [], "a name in a comment is no dependency");
  assert.deepEqual(affectedApps(["kotlin/lib-a/A.kt"], synthetic), KOTLIN_APPS, "a module no app includes tells every Kotlin app");
});

test("file-engine changes notify only file-engine apps", () => {
  assert.deepEqual(affectedApps(["kotlin/file-engine/build.gradle.kts"]), FILE_APPS);
  assert.deepEqual(affectedApps(["kotlin/file-engine-android/build.gradle.kts"]), FILE_APPS);
  assert.deepEqual(affectedApps([".github/workflows/file-engine.yml", "specs/log.md"]), FILE_APPS);
  assert.deepEqual(FILE_APPS, ["ks-streamflix"]);
  assert.ok(KOTLIN_APPS.includes("ks-streamflix"));
  assert.ok(ALL_APPS.includes("ks-streamflix"));
});

test("app lock changes notify only the apps that take it, by module and by workflow", () => {
  assert.deepEqual(affectedApps(["kotlin/utility-applock-android/src/main/kotlin/A.kt"]), APPLOCK_APPS);
  assert.deepEqual(affectedApps([".github/workflows/applock-android.yml", "specs/log.md"]), APPLOCK_APPS);
  assert.deepEqual(APPLOCK_APPS, ["ks-expense-manager"]);
});

test("changes to the updater's screens notify only the apps that take them, by module and by workflow", () => {
  assert.deepEqual(UPDATE_UI_APPS, ["ks-jaiplayer", "ks-ludo", "ks-vault", "ks-expense-manager", "ks-zipextractor"]);
  assert.deepEqual(affectedApps(["kotlin/utility-app-update-ui/src/commonMain/kotlin/A.kt"]), UPDATE_UI_APPS);
  assert.deepEqual(affectedApps([".github/workflows/app-update-ui.yml"]), UPDATE_UI_APPS);
});

test("Kotlin helper and Kotlin release workflow changes notify Kotlin apps only", () => {
  assert.deepEqual(affectedApps(["kotlin/utility-app-update/src/main/kotlin/A.kt"]), KOTLIN_APPS);
  assert.deepEqual(affectedApps(["kotlin/utility-selftest/src/main/kotlin/A.kt"]), KOTLIN_APPS, "dev-only, but an app pins it with ks-utility");
  assert.deepEqual(affectedApps([".github/workflows/kotlin-app-release.yml"]), KOTLIN_APPS);
});

test("Rust crate notifies Tauri and native Rust apps; TypeScript library and Tauri workflows notify Tauri apps only", () => {
  assert.deepEqual(affectedApps(["rust/src/app_update.rs"]), [...TAURI_APPS, ...RUST_APPS]);
  assert.deepEqual(RUST_APPS, ["ks-code"]);
  assert.deepEqual(affectedApps(["typescript/src/theme.ts"]), TAURI_APPS);
  assert.deepEqual(affectedApps([".github/workflows/tauri-app-release-publish.yml"]), TAURI_APPS);
  assert.deepEqual(affectedApps([".github/actions/tauri-dev-cache/action.yml"]), TAURI_APPS);
});

test("shared catalogue, tools, unknown paths, or empty diff notify every app", () => {
  assert.deepEqual(affectedApps(["lang/common/hi.json"]), ALL_APPS);
  assert.deepEqual(affectedApps(["typescript/tools/suite-check.mjs"]), ALL_APPS);
  assert.deepEqual(affectedApps(["package.json"]), ALL_APPS);
  assert.deepEqual(affectedApps([]), ALL_APPS);
});

test("mixed Kotlin and Tauri changes combine both without duplicates", () => {
  assert.deepEqual(affectedApps(["kotlin/playback-engine/A.kt", "rust/src/lib.rs"]), ["ks-jaiplayer", "ks-streamflix", "ks-download-manager", "ks-forge", "ks-code"]);
});

test("CLI outputs valid JSON and notify-apps.yml uses it", () => {
  const tool = fileURLToPath(new URL("../tools/affected-apps.mjs", import.meta.url));
  const res = spawnSync(process.execPath, [tool, "--json"], { input: "kotlin/playback-engine/a.kt\nspecs/log.md\n", encoding: "utf8" });
  assert.equal(res.status, 0, res.stderr);
  assert.deepEqual(JSON.parse(res.stdout), PLAYBACK_APPS);
  const reposRes = spawnSync(process.execPath, [tool, "--repos-json"], { input: "kotlin/utility-app-update/A.kt\n", encoding: "utf8" });
  assert.equal(reposRes.status, 0, reposRes.stderr);
  const reposJson = JSON.parse(reposRes.stdout);
  assert.equal(reposJson["ks-tv-launcher"], `${DEFAULT_OWNER}/sushma-tv`);
  assert.equal(reposJson["ks-jaiplayer"], `${DEFAULT_OWNER}/jaiplayer`);
  // The apps belong to the owner this repository runs under, so a move needs no edit here.
  const moved = spawnSync(process.execPath, [tool, "--repos-json"], { input: "kotlin/utility-app-update/A.kt\n", encoding: "utf8", env: { ...process.env, GITHUB_REPOSITORY_OWNER: "kslabs-apps" } });
  assert.equal(JSON.parse(moved.stdout)["ks-jaiplayer"], "kslabs-apps/jaiplayer");
  const wf = readFileSync(new URL("../../.github/workflows/notify-apps.yml", import.meta.url), "utf8");
  assert.match(wf, /node typescript\/tools\/notify-plan\.mjs/, "the plan (tag, previous release, apps) is notify-plan.mjs, which uses affected-apps.mjs");
  assert.match(wf, /if: needs\.plan\.outputs\.apps != '\[\]'/);
  assert.doesNotMatch(wf, /repos\/kumasumit\/\$KS_APP\/dispatches/);
  assert.match(wf, /repos\/\$repo\/dispatches/);
});

test("repoFullName and APP_REPOS map all 11 apps to this repository's owner", () => {
  assert.equal(ALL_APPS.length, 11);
  assert.equal(APP_SLUGS["ks-expense-manager"], "dhan-khata");
  assert.equal(APP_SLUGS["ks-ludo"], "pachisi-ludo");
  assert.equal(APP_SLUGS["ks-code"], "karya-code");
  assert.ok(KOTLIN_APPS.includes("ks-ludo"));
  assert.ok(RUST_APPS.includes("ks-code"));
  assert.ok(ALL_APPS.includes("ks-ludo"));
  assert.ok(ALL_APPS.includes("ks-code"));
  for (const app of ALL_APPS) {
    assert.equal(repoFullName(app), `${DEFAULT_OWNER}/${APP_SLUGS[app]}`);
    assert.equal(APP_REPOS[app], `${DEFAULT_OWNER}/${APP_SLUGS[app]}`);
  }
});
