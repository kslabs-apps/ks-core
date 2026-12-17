import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { test } from "node:test";

const decoder = (path: string) => readFileSync(new URL(`../../kotlin/playback-engine/ffmpeg/${path}`, import.meta.url), "utf8");

// issue: KU-080
test("the Android decoder library is linked for 16 KB memory pages, and every native build checks it", () => {
  const linked = /if\(([^\n]*)\)\s*target_link_options\(ffmpegJNI PRIVATE "-Wl,-z,max-page-size=16384"\)/.exec(decoder("src/main/cpp/CMakeLists.txt"));
  assert.ok(linked, "the linker option is missing");
  for (const abi of ["arm64-v8a", "x86_64"]) assert.ok(linked[1].includes(`"${abi}"`), `${abi} is left out`);
  assert.match(decoder("build.gradle.kts"), /name == "merge\$\{name\}NativeLibs" \}\.configureEach \{ finalizedBy\(check\) \}/);
});
