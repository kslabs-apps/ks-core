import { test } from "node:test";
import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";
// @ts-ignore: plain JS module
import {
  analyzeGradleGraph,
  checkGradleGraph,
  classifyModule,
  parseGradleModules,
  parseProjectDeps,
} from "../tools/ks-gradle-graph-check.mjs";

const here = dirname(fileURLToPath(import.meta.url));
const toolPath = join(here, "../tools/ks-gradle-graph-check.mjs");

function write(root: string, rel: string, text: string) {
  mkdirSync(dirname(join(root, rel)), { recursive: true });
  writeFileSync(join(root, rel), text);
}

test("classifyModule distinguishes api, testkit, plugin, app, and impl", () => {
  assert.equal(classifyModule(":shared:plugin-api"), "api");
  assert.equal(classifyModule(":shared:plugin-testkit"), "testkit");
  assert.equal(classifyModule(":shared:plugins:media"), "plugin");
  assert.equal(classifyModule(":shared:server"), "impl");
  assert.equal(classifyModule(":feature:auth-impl"), "impl");
  assert.equal(classifyModule(":desktop:mac"), "app");
});

test("parseProjectDeps ignores comments and test dependencies", () => {
  const kts = `
    dependencies {
      implementation(project(":shared:plugin-api"))
      // implementation(project(":shared:plugins:ignored"))
      testImplementation(project(":shared:plugin-testkit"))
      desktopTest {
        implementation(project(":feature:debug-impl"))
      }
      api(project(":shared:api"))
    }
  `;
  assert.deepEqual(
    parseProjectDeps(kts).map((d: any) => d.target),
    [":shared:plugin-api", ":shared:api"],
  );
});

test("checkGradleGraph enforces no plugin->plugin, no impl->impl, and maxGraphHeight <= 5", () => {
  const clean = new Map<string, Set<string>>([
    [":desktop:mac", new Set([":shared:server", ":shared:plugins:a", ":shared:plugins:b"])],
    [":shared:plugins:a", new Set([":shared:plugin-api"])],
    [":shared:plugins:b", new Set([":shared:plugin-api"])],
    [":shared:server", new Set([":shared:plugin-api"])],
    [":shared:plugin-api", new Set()],
  ]);
  const ok = checkGradleGraph(clean);
  assert.equal(ok.ok, true);
  assert.equal(ok.maxHeight, 2);

  const bad = new Map<string, Set<string>>([
    [":shared:plugins:a", new Set([":shared:plugins:b", ":shared:server"])],
    [":shared:plugins:b", new Set()],
    [":shared:server", new Set()],
    [":feature:one-impl", new Set([":feature:two-impl"])],
    [":feature:two-impl", new Set()],
  ]);
  const fail = checkGradleGraph(bad);
  assert.equal(fail.ok, false);
  assert.ok(fail.violations.some((v: any) => v.rule === "no-plugin-to-plugin" && v.from === ":shared:plugins:a" && v.to === ":shared:plugins:b"));
  assert.ok(fail.violations.some((v: any) => v.rule === "no-impl-to-impl" && v.from === ":shared:plugins:a" && v.to === ":shared:server"));
  assert.ok(fail.violations.some((v: any) => v.rule === "no-impl-to-impl" && v.from === ":feature:one-impl" && v.to === ":feature:two-impl"));

  // Height 5 passes; height 6 fails.
  const height5 = new Map<string, Set<string>>([
    [":m0", new Set([":m1"])],
    [":m1", new Set([":m2"])],
    [":m2", new Set([":m3"])],
    [":m3", new Set([":m4"])],
    [":m4", new Set([":m5"])],
    [":m5", new Set()],
  ]);
  assert.equal(checkGradleGraph(height5).ok, true);
  assert.equal(analyzeGradleGraph(height5).maxHeight, 5);

  const height6 = new Map(height5);
  height6.set(":m5", new Set([":m6"]));
  height6.set(":m6", new Set());
  const tooTall = checkGradleGraph(height6);
  assert.equal(tooTall.ok, false);
  assert.ok(tooTall.violations.some((v: any) => v.rule === "max-graph-height" && v.height === 6));
});

test("checkGradleGraph detects cycles without infinite recursion", () => {
  const cyclic = new Map<string, Set<string>>([
    [":a-api", new Set([":b-api"])],
    [":b-api", new Set([":a-api"])],
  ]);
  const res = checkGradleGraph(cyclic);
  assert.equal(res.ok, false);
  assert.ok(res.violations.some((v: any) => v.rule === "no-cycle"));
});

test("ks-gradle-graph-check CLI scans a temp Gradle repo", () => {
  const root = mkdtempSync(join(tmpdir(), "ks-graph-"));
  try {
    write(root, "shared/plugin-api/build.gradle.kts", "dependencies {}\n");
    write(root, "shared/plugins/foo/build.gradle.kts", 'dependencies { implementation(project(":shared:plugin-api")) }\n');
    write(root, "shared/server/build.gradle.kts", 'dependencies { implementation(project(":shared:plugin-api")) }\n');
    const out = execFileSync(process.execPath, [toolPath, root, "--json"], { encoding: "utf8" });
    const parsed = JSON.parse(out);
    assert.equal(parsed.ok, true);
    assert.equal(parsed.moduleCount, 3);
    assert.equal(parseGradleModules(root).size, 3);

    // Introduce plugin -> server impl violation and expect exit 1.
    write(root, "shared/plugins/foo/build.gradle.kts", 'dependencies { implementation(project(":shared:server")) }\n');
    assert.throws(
      () => execFileSync(process.execPath, [toolPath, root], { encoding: "utf8", stdio: "pipe" }),
      (err: any) => err.status === 1 && /no-impl-to-impl/.test(err.stdout),
    );
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});
