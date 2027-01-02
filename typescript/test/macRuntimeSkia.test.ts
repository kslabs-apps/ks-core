// Guards for shared stripOtherChipSkia, ad-hoc re-sealing, and --enable-native-access in
// kotlin/desktop/mac-runtime.gradle.kts (Spec 107 S1, KU-095, KU-096).
import { test } from "node:test";
import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { chmodSync, existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";

const scriptUrl = new URL("../../kotlin/desktop/mac-runtime.gradle.kts", import.meta.url);
const scriptPath = decodeURIComponent(scriptUrl.pathname);
const script = readFileSync(scriptUrl, "utf8");

function findGradle(): string | null {
  for (const candidate of ["/opt/homebrew/bin/gradle", "/usr/local/bin/gradle", "gradle"]) {
    const res = spawnSync(candidate, ["--version"], { encoding: "utf8" });
    if (res.status === 0) return candidate;
  }
  return null;
}

function runCmd(cmd: string, args: string[], cwd?: string) {
  const res = spawnSync(cmd, args, { cwd, encoding: "utf8" });
  return { status: res.status ?? -1, stdout: res.stdout ?? "", stderr: res.stderr ?? "", out: `${res.stdout ?? ""}${res.stderr ?? ""}` };
}

function makeFakeAppBundle(appPath: string, bundleId: string, name: string, signAdHoc: boolean) {
  const contents = join(appPath, "Contents");
  const macOs = join(contents, "MacOS");
  const appDir = join(contents, "app");
  mkdirSync(macOs, { recursive: true });
  mkdirSync(appDir, { recursive: true });
  writeFileSync(
    join(contents, "Info.plist"),
    `<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict>
  <key>CFBundleExecutable</key><string>dummy</string>
  <key>CFBundleIdentifier</key><string>${bundleId}</string>
  <key>CFBundleName</key><string>${name}</string>
  <key>CFBundlePackageType</key><string>APPL</string>
</dict></plist>\n`,
  );
  const bin = join(macOs, "dummy");
  writeFileSync(bin, "#!/bin/sh\nexit 0\n");
  chmodSync(bin, 0o755);

  // Unpacked current-chip Skia dylib + jar containing both arm64 and wrong-arch x64 dylibs.
  writeFileSync(join(appDir, "libskiko-macos-arm64.dylib"), "arm64-dylib-data");
  const jarStaging = mkdtempSync(join(tmpdir(), "skiko-jar-"));
  try {
    mkdirSync(join(jarStaging, "META-INF"), { recursive: true });
    writeFileSync(join(jarStaging, "META-INF", "MANIFEST.MF"), "Manifest-Version: 1.0\n");
    writeFileSync(join(jarStaging, "libskiko-macos-arm64.dylib"), "arm64-dylib-data");
    writeFileSync(join(jarStaging, "libskiko-macos-arm64.dylib.sha256"), "arm64-sha");
    writeFileSync(join(jarStaging, "libskiko-macos-x64.dylib"), "x64-wrong-arch-data");
    writeFileSync(join(jarStaging, "libskiko-macos-x64.dylib.sha256"), "x64-sha");
    const jarPath = join(appDir, "skiko-awt-runtime-macos-arm64-0.9.9.jar");
    const zip = runCmd("/usr/bin/zip", ["-qr", jarPath, "."], jarStaging);
    assert.equal(zip.status, 0, `zip failed: ${zip.out}`);
  } finally {
    rmSync(jarStaging, { recursive: true, force: true });
  }

  if (signAdHoc) {
    const sign = runCmd("codesign", ["--force", "--deep", "--sign", "-", appPath]);
    assert.equal(sign.status, 0, `initial ad-hoc sign failed: ${sign.out}`);
    const verify = runCmd("codesign", ["--verify", "--deep", "--strict", appPath]);
    assert.equal(verify.status, 0, `initial codesign verify failed: ${verify.out}`);
  }
}

function listZipEntries(jarPath: string): string[] {
  const res = runCmd("/usr/bin/unzip", ["-Z1", jarPath]);
  assert.equal(res.status, 0, `unzip -Z1 failed for ${jarPath}: ${res.out}`);
  return res.stdout.trim().split("\n").filter(Boolean);
}

// issue: KU-095
test("mac-runtime.gradle.kts strips other-chip Skia dylib without double-registering and fails if any remains", () => {
  assert.match(script, /val stripName = "stripOtherChipSkia\$type"/);
  assert.match(script, /if \(tasks\.names\.contains\(stripName\)\)/, "must guard against double-registration");
  assert.match(script, /tasks\.named\(stripName\)/, "must reuse existing stripOtherChipSkia task");
  assert.match(script, /dependsOn\("create\$\{type\}Distributable"\)/);
  assert.match(script, /finalizedBy\(strip\)/, "must finalize create*Distributable for own-build apps");
  assert.match(script, /it\.name == "vlcPluginCache\$type" \|\| it\.name == "appCds\$type"/);
  assert.match(script, /it\.name\.startsWith\("package\$type"\) &&/);
  assert.match(script, /skiko-awt-runtime-macos-/);
  assert.match(script, /libskiko-macos-/);
  assert.match(script, /throw GradleException\("Wrong-architecture Skia library still present in/);
  assert.match(script, /stripped\.delete\(\)/, "must clean up temp jar on error");
  assert.match(script, /task\.logger\.lifecycle\("Skia:/, "must use task.logger for configuration cache safety");
  assert.doesNotMatch(script, /\n\s+logger\.lifecycle\(/, "must not capture script-object logger inside doLast");
});

const gradleBin = process.platform === "darwin" ? findGradle() : null;

// issue: KU-096
test("real Gradle task graph, jar stripping, ad-hoc re-sealing, and --enable-native-access survive Compose afterEvaluate", {
  skip: process.platform !== "darwin" || !gradleBin,
}, () => {
  const root = mkdtempSync(join(tmpdir(), "mac-runtime-r2-"));
  const escapedScript = scriptPath.replace(/\\/g, "\\\\").replace(/"/g, '\\"');
  try {
    mkdirSync(join(root, "desktop", "mac"), { recursive: true });
    mkdirSync(join(root, "existing-app"), { recursive: true });

    writeFileSync(
      join(root, "settings.gradle.kts"),
      `rootProject.name = "mac-runtime-r2"\ninclude(":desktop:mac", ":existing-app")\n`,
    );

    const mockTaskClasses = `
abstract class MockRuntimeImageTask : DefaultTask() {
    @get:Input
    abstract val javaHome: Property<String>
}
abstract class MockJPackageTask : DefaultTask() {
    @get:Input
    abstract val launcherJvmArgs: ListProperty<String>
    @get:Internal
    abstract val label: Property<String>
    @TaskAction
    fun run() {
        logger.lifecycle("LAUNCHER_\${label.get()}=" + launcherJvmArgs.get().joinToString("|"))
    }
}
`;

    // Own-build style module (Potli Zip / Kiran Beam): no pre-registered stripOtherChipSkia*.
    writeFileSync(
      join(root, "desktop", "mac", "build.gradle.kts"),
      `${mockTaskClasses}
tasks.register<MockRuntimeImageTask>("createRuntimeImage") {
    javaHome.set("/old/java/17")
}
val createDev = tasks.register<MockJPackageTask>("createDistributable") {
    label.set("DEV")
    launcherJvmArgs.set(listOf("-Xms64m"))
}
val createRel = tasks.register<MockJPackageTask>("createReleaseDistributable") {
    label.set("REL")
    launcherJvmArgs.set(listOf("-Xmx512m"))
}
val checkNatives = tasks.register("checkPackagedNatives") { dependsOn(createDev) }
val checkRelNatives = tasks.register("checkReleasePackagedNatives") { dependsOn(createRel) }
tasks.register("createDistributableSelfTestCheck") { dependsOn(createDev) }
tasks.register("createReleaseDistributableSelfTestCheck") { dependsOn(createRel) }
tasks.register("packageDmg") { dependsOn(checkNatives) }
tasks.register("packageReleaseDmg") { dependsOn(checkRelNatives) }

apply(from = "${escapedScript}")

// Simulate Compose Desktop 1.12.2 overwriting launcherJvmArgs inside afterEvaluate.
afterEvaluate {
    tasks.named<MockJPackageTask>("createDistributable").configure {
        launcherJvmArgs.set(listOf("-Xms64m", "-Dapp=dev"))
    }
    tasks.named<MockJPackageTask>("createReleaseDistributable").configure {
        launcherJvmArgs.set(listOf("-Xmx512m", "--enable-native-access=ALL-UNNAMED"))
    }
}
`,
    );

    // Existing-task style module (JaiPlayer): pre-registers stripOtherChipSkia* with dependsOn(create*Distributable).
    writeFileSync(
      join(root, "existing-app", "build.gradle.kts"),
      `${mockTaskClasses}
tasks.register<MockJPackageTask>("createDistributable") {
    label.set("EX_DEV")
    launcherJvmArgs.set(listOf("-Xms64m"))
}
tasks.register<MockJPackageTask>("createReleaseDistributable") {
    label.set("EX_REL")
    launcherJvmArgs.set(listOf("-Xmx512m"))
}
for (type in listOf("", "Release")) {
    val appDir = layout.buildDirectory.dir(if (type == "") "compose/binaries/main/app" else "compose/binaries/main-release/app")
    tasks.register("stripOtherChipSkia$type") {
        dependsOn("create\${type}Distributable")
        doLast {
            val contents = appDir.get().asFile.listFiles { f -> f.name.endsWith(".app") }?.singleOrNull()
                ?.let { File(it, "Contents/app") } ?: return@doLast
            val unpacked = contents.list()?.filter { it.startsWith("libskiko-macos-") && it.endsWith(".dylib") }.orEmpty()
            if (unpacked.isEmpty()) return@doLast
            contents.listFiles { f -> f.name.startsWith("skiko-awt-runtime-macos-") && f.extension == "jar" }.orEmpty().forEach { jar ->
                val unused = { name: String -> name.startsWith("libskiko-macos-") && unpacked.none { name.startsWith(it) } }
                val tmp = File(jar.path + ".tmp")
                java.util.zip.ZipFile(jar).use { zip ->
                    java.util.zip.ZipOutputStream(tmp.outputStream()).use { out ->
                        zip.entries().asSequence().filterNot { unused(it.name) }.forEach { entry ->
                            out.putNextEntry(java.util.zip.ZipEntry(entry.name).apply { time = entry.time })
                            zip.getInputStream(entry).use { it.copyTo(out) }
                            out.closeEntry()
                        }
                    }
                }
                check(tmp.renameTo(jar) || (jar.delete() && tmp.renameTo(jar)))
            }
        }
    }
}
apply(from = "${escapedScript}")
`,
    );

    // (a) Real Gradle --dry-run checks (DEV, Release, packageReleaseDmg ordering, existing-app no cycle).
    const dryRel = runCmd(gradleBin!, ["-p", root, ":desktop:mac:createReleaseDistributable", "--dry-run", "--no-daemon"]);
    assert.equal(dryRel.status, 0, `dry-run release failed:\n${dryRel.out}`);
    assert.match(dryRel.out, /:desktop:mac:createReleaseDistributable SKIPPED/);
    assert.match(dryRel.out, /:desktop:mac:stripOtherChipSkiaRelease SKIPPED/);

    const dryDev = runCmd(gradleBin!, ["-p", root, ":desktop:mac:createDistributable", "--dry-run", "--no-daemon"]);
    assert.equal(dryDev.status, 0, `dry-run dev failed:\n${dryDev.out}`);
    assert.match(dryDev.out, /:desktop:mac:createDistributable SKIPPED/);
    assert.match(dryDev.out, /:desktop:mac:stripOtherChipSkia SKIPPED/);

    const dryPkg = runCmd(gradleBin!, ["-p", root, ":desktop:mac:packageReleaseDmg", "--dry-run", "--no-daemon"]);
    assert.equal(dryPkg.status, 0, `dry-run packageReleaseDmg failed:\n${dryPkg.out}`);
    const idxCreate = dryPkg.out.indexOf(":desktop:mac:createReleaseDistributable SKIPPED");
    const idxStrip = dryPkg.out.indexOf(":desktop:mac:stripOtherChipSkiaRelease SKIPPED");
    const idxCheck = dryPkg.out.indexOf(":desktop:mac:checkReleasePackagedNatives SKIPPED");
    const idxPkg = dryPkg.out.indexOf(":desktop:mac:packageReleaseDmg SKIPPED");
    assert.ok(idxCreate >= 0 && idxStrip > idxCreate && idxCheck > idxStrip && idxPkg > idxCheck, `unexpected order:\n${dryPkg.out}`);

    const dryExisting = runCmd(gradleBin!, ["-p", root, ":existing-app:createReleaseDistributable", "--dry-run", "--no-daemon"]);
    assert.equal(dryExisting.status, 0, `dry-run existing-app failed:\n${dryExisting.out}`);
    assert.match(dryExisting.out, /:existing-app:createReleaseDistributable SKIPPED/);
    assert.match(dryExisting.out, /:existing-app:stripOtherChipSkiaRelease SKIPPED/);

    // (b) Real jar stripping + codesign re-seal & strict verification for DEV, Release, and existing-app.
    const devApp = join(root, "desktop", "mac", "build", "compose", "binaries", "main", "app", "Dummy DEV.app");
    const relApp = join(root, "desktop", "mac", "build", "compose", "binaries", "main-release", "app", "Dummy.app");
    const existingApp = join(root, "existing-app", "build", "compose", "binaries", "main-release", "app", "Existing.app");
    makeFakeAppBundle(devApp, "com.ks.test.dev", "Dummy DEV", true);
    makeFakeAppBundle(relApp, "com.ks.test.rel", "Dummy", true);
    makeFakeAppBundle(existingApp, "com.ks.test.existing", "Existing", true);

    const exec = runCmd(gradleBin!, [
      "-p",
      root,
      ":desktop:mac:createDistributable",
      ":desktop:mac:createReleaseDistributable",
      ":existing-app:stripOtherChipSkiaRelease",
      "--no-daemon",
      "--configuration-cache",
    ]);
    assert.equal(exec.status, 0, `real Gradle execution failed:\n${exec.out}`);

    for (const [label, app] of [
      ["dev", devApp],
      ["release", relApp],
      ["existing", existingApp],
    ] as const) {
      const jar = join(app, "Contents", "app", "skiko-awt-runtime-macos-arm64-0.9.9.jar");
      assert.ok(existsSync(jar), `${label} jar missing`);
      const entries = listZipEntries(jar);
      assert.ok(!entries.some((e) => e.includes("libskiko-macos-x64")), `${label} still has wrong-arch x64 entry: ${entries.join(", ")}`);
      assert.ok(entries.includes("libskiko-macos-arm64.dylib"), `${label} lost arm64 dylib: ${entries.join(", ")}`);
      assert.ok(entries.includes("META-INF/MANIFEST.MF"), `${label} lost manifest: ${entries.join(", ")}`);
      const verify = runCmd("codesign", ["--verify", "--deep", "--strict", app]);
      assert.equal(verify.status, 0, `${label} codesign verify failed:\n${verify.out}`);
    }

    assert.match(exec.out, /Skia: re-sealed ad-hoc bundle Dummy DEV\.app/);
    assert.match(exec.out, /Skia: re-sealed ad-hoc bundle Dummy\.app/);
    assert.match(exec.out, /Skia: re-sealed ad-hoc bundle Existing\.app/);

    // (c) --enable-native-access=ALL-UNNAMED survives afterEvaluate overwrite and is never duplicated.
    const devArgsLine = exec.out.match(/LAUNCHER_DEV=(.+)/)?.[1];
    assert.ok(devArgsLine, `missing LAUNCHER_DEV in output:\n${exec.out}`);
    const devArgs = devArgsLine.trim().split("|");
    assert.ok(devArgs.includes("-Dapp=dev"), `DEV args missing afterEvaluate value: ${devArgs}`);
    assert.equal(
      devArgs.filter((a) => a === "--enable-native-access=ALL-UNNAMED").length,
      1,
      `DEV args must contain --enable-native-access=ALL-UNNAMED exactly once: ${devArgs}`,
    );

    const relArgsLine = exec.out.match(/LAUNCHER_REL=(.+)/)?.[1];
    assert.ok(relArgsLine, `missing LAUNCHER_REL in output:\n${exec.out}`);
    const relArgs = relArgsLine.trim().split("|");
    assert.ok(relArgs.includes("-Xmx512m"), `REL args missing -Xmx512m: ${relArgs}`);
    assert.equal(
      relArgs.filter((a) => a === "--enable-native-access=ALL-UNNAMED").length,
      1,
      `REL args must not duplicate --enable-native-access=ALL-UNNAMED: ${relArgs}`,
    );
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});
