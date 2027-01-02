// The capability rules of ks-suite-check (typescript/tools/capability-check.mjs, AST-045): a minimal host, an
// unwanted backend, an app dependency and a leaked test kit, for ks-utility itself and for an app.
import { test } from "node:test";
import assert from "node:assert/strict";
import { mkdirSync, mkdtempSync, readFileSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";
// @ts-ignore: a plain JavaScript module
import { appCapabilityProblems, CAPABILITIES, catalogueAliases, MODULE_POLICY, targetOf, utilityCapabilityProblems } from "../tools/capability-check.mjs";
// @ts-ignore: a plain JavaScript module
import { suiteCheck, PLATFORM_FOLDERS, PUBLIC_MODULES } from "../tools/suite-check.mjs";
import { execFileSync } from "node:child_process";

const langTool = join(dirname(fileURLToPath(import.meta.url)), "../tools/lang.mjs");

/** ks-utility's modules as files: the real policy's shape, one build file each, with `extra` replacing some. */
function utility(extra: Record<string, string> = {}) {
  const files: Record<string, string> = {
    "kotlin/utility-json/build.gradle.kts": "", "kotlin/utility-json/settings.gradle.kts": "",
    "kotlin/utility-lang/build.gradle.kts": 'dependencies { implementation(project(":utility-json")) }',
    "kotlin/media-core/build.gradle.kts": "", "kotlin/media-core/settings.gradle.kts": "",
    "kotlin/archive-engine/build.gradle.kts": "", "kotlin/archive-engine/settings.gradle.kts": "",
    "kotlin/file-engine/build.gradle.kts": 'dependencies { api("com.ks:archive-engine") }', "kotlin/file-engine/settings.gradle.kts": 'includeBuild("../archive-engine")',
    "kotlin/playback-engine/build.gradle.kts": 'dependencies { implementation("com.ks:media-core"); implementation("androidx.media3:media3-exoplayer:1") }', "kotlin/playback-engine/settings.gradle.kts": 'includeBuild("../media-core")',
    "kotlin/playback-ui/build.gradle.kts": 'dependencies { api("com.ks:playback-engine") }\nval desktopTest by getting { dependencies { implementation(project(":playback-ui-testkit")) } }', "kotlin/playback-ui/settings.gradle.kts": 'includeBuild("../playback-engine")',
    ...extra,
  };
  return { files: Object.keys(files), read: (f: string) => files[f] ?? "" };
}
const problems = (extra?: Record<string, string>) => { const u = utility(extra); return utilityCapabilityProblems(u.files, u.read) as string[]; };

// issue: KU-052
test("ks-utility: a graph that keeps to its policy has no problem; the real repository too", () => {
  assert.deepEqual(problems(), []);
  const root = fileURLToPath(new URL("../../", import.meta.url));
  const files = execFileSync("git", ["-C", root, "ls-files", "kotlin"], { encoding: "utf8" }).split("\n").filter(Boolean);
  assert.deepEqual(utilityCapabilityProblems(files, (f: string) => { try { return readFileSync(join(root, f), "utf8"); } catch { return ""; } }), []);
});

// issue: KU-052
test("ks-utility: a minimal host gets no engine, and a module cannot reach one", () => {
  const p = problems({ "kotlin/utility-lang/build.gradle.kts": 'dependencies { implementation(project(":utility-json")); implementation("com.ks:playback-engine") }' }).join(" | ");
  assert.match(p, /kotlin\/utility-lang: needs playback-engine, which its capability policy does not allow/);
  assert.match(problems({ "kotlin/media-core/build.gradle.kts": 'dependencies { implementation("com.ks:utility-lang") }' }).join(" | "), /media-core: needs utility-lang/);
  assert.match(problems({ "kotlin/file-engine/build.gradle.kts": 'dependencies { api("com.ks:archive-engine"); api("com.ks:playback-engine") }' }).join(" | "), /file-engine: needs playback-engine/);
});

// issue: KU-052
test("ks-utility: an unwanted backend in a module that must stay pure", () => {
  assert.match(problems({ "kotlin/media-core/build.gradle.kts": 'dependencies { implementation("androidx.media3:media3-exoplayer:1.4") }' }).join(" | "), /media-core must stay free of backends/);
  assert.match(problems({ "kotlin/archive-engine/build.gradle.kts": 'dependencies { implementation("org.bytedeco:javacv:1") }' }).join(" | "), /archive-engine must stay free of backends/);
  assert.match(problems({ "kotlin/file-engine/build.gradle.kts": 'dependencies { api("com.ks:archive-engine"); implementation("org.jetbrains.compose.ui:ui:1") }' }).join(" | "), /file-engine must stay free of backends/);
  assert.deepEqual(problems(), [], "the playback engine itself may use Media3");
  assert.deepEqual(problems({ "kotlin/archive-engine/gradle/libs.versions.toml": "# a note about exoplayer\n[versions]\nkotlin = \"2\"\n" }), [], "a comment is no dependency");
});

// issue: KU-052
test("ks-utility: an app dependency, in a build file or as a coordinate", () => {
  assert.match(problems({ "kotlin/file-engine/build.gradle.kts": 'dependencies { api("com.ks:archive-engine") }\n// x\nval u = "https://github.com/kslabs-apps/jaiplayer.git"' }).join(" | "), /names jaiplayer, an app's repository/);
  assert.match(problems({ "kotlin/file-engine/build.gradle.kts": 'dependencies { api("com.ks:archive-engine") }\n// x\nval u = "https://github.com/kumasumit/ks-jaiplayer.git"' }).join(" | "), /names ks-jaiplayer, an app's repository/);
  assert.match(problems({ "kotlin/file-engine/build.gradle.kts": 'dependencies { api("com.ks:archive-engine"); api("com.ks:jaiplayer-core") }' }).join(" | "), /com\.ks:jaiplayer-core is no module of ks-utility/);
});

// issue: KU-052
test("ks-utility: a leaked test kit on a production edge", () => {
  assert.match(problems({ "kotlin/playback-engine/build.gradle.kts": 'dependencies { implementation("com.ks:media-core"); implementation("com.ks:playback-ui-testkit") }' }).join(" | "), /playback-ui-testkit is a test kit used outside tests \(implementation\)/);
  assert.match(problems({ "kotlin/playback-ui/build.gradle.kts": 'dependencies { api("com.ks:playback-engine"); api(project(":playback-ui-testkit")) }' }).join(" | "), /test kit used outside tests/);
  assert.deepEqual(problems(), [], "in a test source set it is fine");
});

const catalogue = '[libraries]\nks-utility = { module = "com.ks:utility" }\nks-archive-engine = { module = "com.ks:archive-engine" }\nks-file-engine = { module = "com.ks:file-engine" }\nks-file-engine-android = { module = "com.ks:file-engine-android" }\nks-playback-engine = { module = "com.ks:playback-engine" }\n';
const app = (files: Record<string, string>, allowed: string[] | null = null) =>
  appCapabilityProblems(Object.entries(files).map(([path, text]) => ({ path, text })), catalogue, allowed) as string[];

// issue: KU-052
test("an app: a catalogue alias, a direct coordinate and the target are read", () => {
  assert.deepEqual(catalogueAliases(catalogue)["libs.ks.file.engine.android"], "file-engine-android");
  assert.equal(targetOf("mobile/android/build.gradle.kts"), "mobile/android");
  assert.equal(targetOf("shared/client/build.gradle.kts"), "shared");
  assert.equal(targetOf("build.gradle.kts"), "root");
  assert.ok(MODULE_POLICY["file-engine"]);
  assert.deepEqual(MODULE_POLICY["utility-journal"], { ks: ["utility-json"], pure: true });
  assert.ok(PUBLIC_MODULES.has("utility-journal"));
  assert.deepEqual(app({ "app/build.gradle.kts": 'dependencies { implementation("com.ks:utility-journal") }' }), []);
});

// issue: KU-052
test("an app: a leaked test kit, an app dependency and an unknown module", () => {
  assert.match(app({ "shared/build.gradle.kts": 'dependencies { implementation("com.ks:playback-ui-testkit") }' }).join(" | "), /playback-ui-testkit is a test kit used outside tests/);
  assert.deepEqual(app({ "shared/build.gradle.kts": 'kotlin { sourceSets { val androidHostTest by getting { dependencies { implementation("com.ks:playback-ui-testkit") } } } }' }), []);
  assert.deepEqual(app({ "shared/build.gradle.kts": 'dependencies { testImplementation("com.ks:playback-ui-testkit") }' }), []);
  assert.match(app({ "shared/build.gradle.kts": 'dependencies { implementation("com.ks:jaiplayer-shared") }' }).join(" | "), /com\.ks:jaiplayer-shared is no module of ks-utility \(an app depends on no other app\)/);
});

// issue: KU-052
test("an app: an Android-only module only in Android targets", () => {
  const dep = "dependencies { implementation(libs.ks.file.engine.android) }";
  assert.match(app({ "desktop/mac/build.gradle.kts": dep }).join(" | "), /file-engine-android is Android only and is taken in desktop\/mac/);
  assert.match(app({ "shared/build.gradle.kts": dep }).join(" | "), /Android only and is taken in shared/);
  assert.deepEqual(app({ "mobile/android/build.gradle.kts": dep }), []);
  const lock = 'dependencies { implementation("com.ks:utility-applock-android") }';
  assert.match(app({ "desktop/windows/build.gradle.kts": lock }).join(" | "), /utility-applock-android is Android only/);
  assert.deepEqual(app({ "mobile/android/build.gradle.kts": lock }), []);
  assert.deepEqual(app({ "tv/google-tv/build.gradle.kts": dep }), []);
  assert.deepEqual(app({ "shared/build.gradle.kts": `kotlin { sourceSets { val androidMain by getting { ${dep} } } }` }), [], "an Android source set of the shared module");
});

test("an app: the self-test helpers only in a dev or test configuration (D61)", () => {
  const dep = (config: string) => `dependencies { ${config}("com.ks:utility-selftest") }`;
  assert.deepEqual(app({ "mobile/android/build.gradle.kts": dep("androidTestImplementation") }), []);
  assert.deepEqual(app({ "desktop/build.gradle.kts": dep("devImplementation") }), []);
  assert.deepEqual(app({ "desktop/build.gradle.kts": dep("desktopDevImplementation") }), []);
  assert.deepEqual(app({ "desktop/build.gradle.kts": `kotlin { sourceSets { val devMain by getting { ${dep("implementation")} } } }` }), []);
  assert.deepEqual(app({ "desktop/build.gradle.kts": dep("testImplementation") }), []);
  for (const config of ["implementation", "api", "debugImplementation", "releaseImplementation", "developmentImplementation"]) {
    assert.match(app({ "desktop/build.gradle.kts": dep(config) }).join(" | "), /utility-selftest is for development builds only/, config);
  }
  assert.match(app({ "shared/build.gradle.kts": 'kotlin { sourceSets { val desktopMain by getting { dependencies { implementation("com.ks:utility-selftest") } } } }' }).join(" | "), /for development builds only/);
});

test("ks-utility: the wrapper and the other modules never take the self-test helpers", () => {
  assert.deepEqual(problems({ "kotlin/utility-selftest/build.gradle.kts": "", "kotlin/utility-selftest/settings.gradle.kts": "" }), []);
  assert.match(problems({ "kotlin/utility-selftest/build.gradle.kts": "", "kotlin/utility/build.gradle.kts": 'dependencies { api(project(":utility-selftest")) }' }).join(" | "), /kotlin\/utility: needs utility-selftest, which its capability policy does not allow/);
});

// issue: KU-052
test("an app: a minimal host lists what it takes; an unwanted backend or one that comes along unlisted is refused", () => {
  const host = { "shared/build.gradle.kts": "dependencies { implementation(libs.ks.utility); implementation(libs.ks.archive.engine) }" };
  assert.deepEqual(app(host, ["utility", "archive-engine"]), []);
  assert.match(app({ "shared/build.gradle.kts": host["shared/build.gradle.kts"] + "\ndependencies { implementation(libs.ks.playback.engine) }" }, ["utility", "archive-engine"]).join(" | "), /takes ks-utility's playback-engine, which "ks-utility-modules" in ks-suite-check\.json does not list/);
  // file-engine brings archive-engine along: listing file-engine reaches it, listing only utility does not allow file-engine
  assert.deepEqual(app({ "shared/build.gradle.kts": "dependencies { implementation(libs.ks.file.engine) }" }, ["file-engine"]), []);
  assert.match(app({ "shared/build.gradle.kts": "dependencies { implementation(libs.ks.file.engine) }" }, ["utility"]).join(" | "), /file-engine, which "ks-utility-modules"/);
  assert.deepEqual(app({ "shared/build.gradle.kts": "dependencies { implementation(libs.ks.playback.engine) }" }), [], "without a list nothing more is asked");
});

// issue: KU-052
test("ks-suite-check: the setting is a list, and the rules run on an app's build files", () => {
  const root = mkdtempSync(join(tmpdir(), "ks-capapp-"));
  const put = (path: string, text: string) => { mkdirSync(dirname(join(root, path)), { recursive: true }); writeFileSync(join(root, path), text); };
  for (const p of PLATFORM_FOLDERS) put(`${p}/README.md`, "x");
  put("mobile/android/build.gradle.kts", 'android { defaultConfig { versionName = providers.gradleProperty("versionName").get() } }\ndependencies { implementation("com.ks:jaiplayer-shared") }\n');
  put("desktop/mac/build.gradle.kts", 'compose.desktop { application { nativeDistributions { macOS { iconFile.set(file("icon.icns")) } } } }\ndependencies { implementation(libs.ks.file.engine.android) }\n');
  put("gradle/libs.versions.toml", catalogue);
  put("shared/src/Updates.kt", "import com.ks.utility.appupdate.AppUpdate\nval x = AppUpdate\n");
  put("shared/lang/en.json", '{\n  "app.title": "KS App"\n}\n'); put("shared/lang/hi.json", '{\n  "app.title": "KS ऐप"\n}\n');
  put("specs/issues.md", "---\ntype: Reference\n---\n\n# Issues\n\n| ID | Found | Platform | Issue | Status | Fixed in | Test |\n|---|---|---|---|---|---|---|\n");
  put("ks-suite-check.json", '{"ks-utility-modules": "utility"}');
  const out = (suiteCheck(root, { langTool }) as string[]).join(" | ");
  assert.match(out, /"ks-utility-modules" is a list of module names/);
  assert.match(out, /com\.ks:jaiplayer-shared is no module of ks-utility/);
  assert.match(out, /file-engine-android is Android only and is taken in desktop\/mac/);
  put("ks-suite-check.json", '{"ks-utility-modules": ["utility"]}');
  assert.match((suiteCheck(root, { langTool }) as string[]).join(" | "), /takes ks-utility's file-engine-android, which "ks-utility-modules"/);
});

// issue: KU-057
test("a capability of a module (archive-engine-no-unrar) is no unknown module, for an app and for ks-utility", () => {
  assert.equal(CAPABILITIES["archive-engine-no-unrar"], "archive-engine");
  const variant = 'dependencies { implementation(libs.ks.archive.engine) { capabilities { requireCapability("com.ks:archive-engine-no-unrar") } } }';
  assert.deepEqual(app({ "shared/build.gradle.kts": variant }), [], "the ZIP-only variant of the archive engine");
  assert.deepEqual(app({ "shared/build.gradle.kts": variant }, ["archive-engine"]), [], "the module in the list covers its variant");
  assert.deepEqual(app({ "shared/build.gradle.kts": variant }, ["archive-engine-no-unrar"]), [], "so does the capability's own name");
  assert.match(app({ "shared/build.gradle.kts": variant }, ["utility"]).join(" | "), /takes ks-utility's archive-engine, which "ks-utility-modules"/, "an unlisted engine is still refused");
  assert.match(app({ "shared/build.gradle.kts": 'dependencies { implementation("com.ks:archive-engine-no-rar") }' }).join(" | "), /com\.ks:archive-engine-no-rar is no module of ks-utility/, "a misspelt name is still unknown");
  assert.deepEqual(problems({ "kotlin/file-engine/build.gradle.kts": 'dependencies { api("com.ks:archive-engine") { capabilities { requireCapability("com.ks:archive-engine-no-unrar") } } }' }), []);
});
