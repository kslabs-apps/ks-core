// Where ks-utility's Kotlin builds take their Gradle plugins from (D45 dependency verification).
import { test } from "node:test";
import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import { readFileSync } from "node:fs";
import { fileURLToPath } from "node:url";

const root = fileURLToPath(new URL("../../", import.meta.url));
const settings = execFileSync("git", ["ls-files", "kotlin/settings.gradle.kts", "kotlin/**/settings.gradle.kts"], { cwd: root, encoding: "utf8" }).split("\n").filter(Boolean);

// The mirror comes before Central: a 429 from Central ends Gradle's lookup, it never reaches a mirror listed after it.
// issue: KU-068, KU-077
test("every Kotlin build takes plugins from Google's mirror of Maven Central, then Maven Central, and JetBrains' never from the Plugin Portal", () => {
  assert.ok(settings.length >= 8, settings.join(" "));
  for (const f of settings) {
    const text = readFileSync(root + f, "utf8");
    const block = /pluginManagement \{\n    repositories \{\n([\s\S]*?)\n    \}\n\}/.exec(text)?.[1];
    assert.ok(block, `${f}: pluginManagement repositories`);
    const central = block.indexOf("mavenCentral()");
    const mirror = block.indexOf('maven("https://maven-central.storage-download.googleapis.com/maven2/")');
    const portal = block.indexOf("gradlePluginPortal");
    assert.ok(mirror >= 0 && central > mirror && portal > central, `${f}: the mirror, then Central, then the Portal`);
    assert.match(block.slice(portal), /gradlePluginPortal \{\n\s+content \{ excludeGroupByRegex\("org\\\\\.jetbrains\(\\\\\.\.\*\)\?"\) \}/, `${f}: no JetBrains plugin from the Portal`);
    const deps = text.slice(text.indexOf("dependencyResolutionManagement"));
    const depMirror = deps.indexOf("maven-central.storage-download.googleapis.com");
    assert.ok(depMirror >= 0 && deps.indexOf("mavenCentral()") > depMirror, `${f}: the same order for dependencies`);
  }
});

// issue: KU-070
test("no workflow saves a Gradle home from a failed job", () => {
  const workflows = execFileSync("git", ["ls-files", ".github/workflows/*.yml"], { cwd: root, encoding: "utf8" }).split("\n").filter(Boolean);
  let n = 0;
  for (const f of workflows) {
    for (const m of readFileSync(root + f, "utf8").matchAll(/cache-read-only: (.*)/g)) {
      if (m[1] === "true") continue;
      n += 1;
      assert.match(m[1], /\|\| job\.status != 'success' \}\}$/, `${f}: ${m[1]}`);
    }
  }
  assert.ok(n >= 16, `${n} setup-gradle caches`);
});
