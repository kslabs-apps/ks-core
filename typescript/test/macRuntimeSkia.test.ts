// Guards for shared stripOtherChipSkia in kotlin/desktop/mac-runtime.gradle.kts (Spec 107 S1).
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";

const script = readFileSync(new URL("../../kotlin/desktop/mac-runtime.gradle.kts", import.meta.url), "utf8");

// issue: KU-095
test("mac-runtime.gradle.kts strips other-chip Skia dylib without double-registering and fails if any remains", () => {
  assert.match(script, /val stripName = "stripOtherChipSkia\$type"/);
  assert.match(script, /if \(tasks\.names\.contains\(stripName\)\)/, "must guard against double-registration");
  assert.match(script, /tasks\.named\(stripName\)/, "must reuse existing stripOtherChipSkia task");
  assert.match(script, /dependsOn\("create\$\{type\}Distributable"\)/);
  assert.match(script, /it\.name == "vlcPluginCache\$type" \|\| it\.name == "appCds\$type"/);
  assert.match(script, /it\.name\.startsWith\("package\$type"\) &&/);
  assert.match(script, /skiko-awt-runtime-macos-/);
  assert.match(script, /libskiko-macos-/);
  assert.match(script, /throw GradleException\("Wrong-architecture Skia library still present in/);
  assert.match(script, /stripped\.delete\(\)/, "must clean up temp jar on error");
  assert.match(script, /task\.logger\.lifecycle\("Skia:/, "must use task.logger for configuration cache safety");
  assert.doesNotMatch(script, /\n\s+logger\.lifecycle\(/, "must not capture script-object logger inside doLast");
});
