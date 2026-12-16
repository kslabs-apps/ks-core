// Size and build evidence per release file (AST-043; typescript/tools/build-evidence.mjs).
import { test } from "node:test";
import assert from "node:assert/strict";
import { mkdirSync, mkdtempSync, readFileSync, writeFileSync } from "node:fs";
import { spawnSync } from "node:child_process";
import { tmpdir } from "node:os";
import { join } from "node:path";
// @ts-ignore: a plain .mjs tool
import { evidence, forbiddenHits, gradleEvidence, markdown, zipEntries } from "../tools/build-evidence.mjs";

const hasZip = spawnSync("zip", ["-v"]).status === 0;

/** A ZIP made by the system's zip from a map of entry -> content. */
function makeZip(dir: string, name: string, entries: Record<string, string>) {
  const src = mkdtempSync(join(tmpdir(), "ks-ev-src-"));
  for (const [p, c] of Object.entries(entries)) {
    mkdirSync(join(src, p, ".."), { recursive: true });
    writeFileSync(join(src, p), c);
  }
  const out = join(dir, name);
  const r = spawnSync("zip", ["-qr", out, ...Object.keys(entries)], { cwd: src });
  assert.equal(r.status, 0, String(r.stderr));
  return out;
}

const GRADLE_LOG = `> Task :shared:compileKotlinDesktop
> Task :shared:ffmpegNativeDownload UP-TO-DATE
> Task :desktop:windows:vlcPluginCacheRelease
> Task :mobile:android:mergeReleaseNativeLibs FROM-CACHE
> Task :desktop:windows:proguardReleaseJars
120 actionable tasks: 51 executed, 7 from cache, 62 up-to-date
`;

test("Gradle evidence: native tasks and their outcomes, Gradle's totals, zero when none", () => {
  const g = gradleEvidence([GRADLE_LOG]);
  assert.deepEqual(g.nativeTasks.map((n: { task: string; outcome: string }) => `${n.task} ${n.outcome}`), [
    ":shared:ffmpegNativeDownload UP-TO-DATE", ":desktop:windows:vlcPluginCacheRelease EXECUTED", ":mobile:android:mergeReleaseNativeLibs FROM-CACHE",
  ]);
  assert.equal(g.nativeExecuted, 1);
  assert.deepEqual(g.totals, ["120 actionable: 51 executed, 7 from cache, 62 up-to-date"]);
  const none = gradleEvidence(["> Task :a:compileKotlin\n"]);
  assert.equal(none.nativeTasks.length, 0);
  assert.equal(none.nativeExecuted, 0);
});

test("forbidden patterns: globs on names and paths; none given finds nothing", () => {
  assert.deepEqual(forbiddenHits(["*ffmpeg*"], ["app/javacv-ffmpeg-7.1.jar"]), [{ pattern: "*ffmpeg*", where: "app/javacv-ffmpeg-7.1.jar" }]);
  assert.deepEqual(forbiddenHits(["pdfbox-*.jar"], ["lib/pdfbox-3.0.jar"]), [{ pattern: "pdfbox-*.jar", where: "lib/pdfbox-3.0.jar" }]);
  assert.deepEqual(forbiddenHits([], ["x"]), []);
  assert.deepEqual(forbiddenHits(["*vlc*"], ["kotlin-stdlib.jar"]), []);
});

test("an APK: entries, dex, natives by ABI, renamed .bin natives, recorded libraries, SHA-256", { skip: !hasZip }, () => {
  const dir = mkdtempSync(join(tmpdir(), "ks-ev-"));
  const apk = makeZip(dir, "ks-app-v1.0.0.apk", {
    "classes.dex": "dex", "classes2.dex": "dex2",
    "lib/arm64-v8a/libvlc.so": "so".repeat(100), "lib/x86_64/libvlc.so": "so",
    "natives/macos-arm64/libks_unrar.dylib.bin": "bin",
    "META-INF/androidx.core_core.version": "1.15.0\n",
    "res/raw/a.txt": "a",
  });
  assert.equal(zipEntries(readFileSync(apk)).length, 7);
  const r = evidence({ platform: "android", variant: "dev", files: [apk], gradleLogs: [], forbidden: ["*ffmpeg*"] });
  const f = r.files[0];
  assert.equal(f.entries, 7);
  assert.deepEqual(f.dex.map((d: { name: string }) => d.name), ["classes.dex", "classes2.dex"]);
  assert.deepEqual(f.nativeByAbi, { "arm64-v8a": 1, x86_64: 1, other: 1 });
  assert.deepEqual(f.renamedNatives.map((n: { path: string }) => n.path), ["natives/macos-arm64/libks_unrar.dylib.bin"]);
  assert.deepEqual(f.libraries, ["androidx.core_core:1.15.0"]);
  assert.match(f.sha256, /^[0-9a-f]{64}$/);
  assert.equal(r.failed, false);
  assert.deepEqual(r.forbidden.hits, []);
  assert.match(markdown(r), /none found \(1 patterns checked\)/);
  const bad = evidence({ platform: "android", variant: "prod", files: [apk], forbidden: ["libvlc.so"], report: true });
  assert.equal(bad.failed, true, "a forbidden module fails a production build too");
});

test("an app image: footprint, runtime class path, natives in jars, the installed budget", { skip: !hasZip }, () => {
  const dir = mkdtempSync(join(tmpdir(), "ks-ev-img-"));
  const image = join(dir, "KS App");
  mkdirSync(join(image, "app"), { recursive: true });
  mkdirSync(join(image, "runtime/lib"), { recursive: true });
  writeFileSync(join(image, "runtime/lib/libjvm.dylib"), "j".repeat(1000));
  makeZip(join(image, "app"), "archive-engine.jar", { "natives/macos-arm64/libks_unrar.dylib.bin": "b", "com/ks/A.class": "c" });
  makeZip(join(image, "app"), "kotlin-stdlib.jar", { "kotlin/A.class": "c" });
  const msi = join(dir, "ks-app-v1.0.0-windows-x64.msi");
  writeFileSync(msi, "msi bytes");
  const total = 1000 + readFileSync(join(image, "app/archive-engine.jar")).length + readFileSync(join(image, "app/kotlin-stdlib.jar")).length;
  const within = evidence({ platform: "windows", variant: "dev", files: [msi], appImages: [image], budgets: { installed: { windowsApp: total } } });
  const a = within.appImages[0];
  assert.equal(a.installedBytes, total);
  assert.equal(a.runtimeBytes, 1000);
  assert.deepEqual(a.runtimeClasspath.map((j: { jar: string }) => j.jar).sort(), ["archive-engine.jar", "kotlin-stdlib.jar"]);
  assert.equal(a.renamedNatives, 1);
  assert.equal(a.nativeLibraries.length, 0, "the runtime's own natives are not the app's");
  assert.equal(within.failed, false);
  const over = evidence({ platform: "windows", variant: "dev", files: [msi], appImages: [image], budgets: { installed: { windowsApp: Math.floor(total / 2) } } });
  assert.equal(over.failed, true, "DEV: over the installed budget fails");
  assert.equal(evidence({ platform: "windows", variant: "prod", files: [msi], appImages: [image], budgets: { installed: { windowsApp: Math.floor(total / 2) } }, report: true }).failed, false, "production: reported");
});

test("missing evidence fails a DEV build and is reported in production", () => {
  assert.equal(evidence({ platform: "mac", variant: "dev", files: ["/nonexistent.dmg"] }).failed, true);
  assert.equal(evidence({ platform: "mac", variant: "dev", files: [] }).failed, true);
  assert.equal(evidence({ platform: "mac", variant: "prod", files: ["/nonexistent.dmg"], report: true }).failed, false);
  const dir = mkdtempSync(join(tmpdir(), "ks-ev-bad-"));
  writeFileSync(join(dir, "x.apk"), "not a zip");
  assert.match(evidence({ platform: "android", variant: "dev", files: [join(dir, "x.apk")] }).problems.join(), /could not be read/);
});
