// Releases built on our own computers (typescript/tools/release-build.mjs, specs/own-build.md):
// every program that would build, sign or upload is a stand-in. Also run on Windows by
// .github/workflows/own-build.yml, for the link into the kept code and the steps through Git Bash.
import { test } from "node:test";
import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { createHash } from "node:crypto";
import { chmodSync, existsSync, mkdirSync, mkdtempSync, readFileSync, readdirSync, realpathSync, rmSync, statfsSync, symlinkSync, writeFileSync } from "node:fs";
import { homedir, tmpdir } from "node:os";
import { basename, dirname, join } from "node:path";
import { fileURLToPath } from "node:url";
// @ts-ignore: a plain JavaScript module
import { CHECKED_LOCK_MARKER, TARGET_CACHE_MARKER, assertDedicatedReleaseCargoHome, computeTargetCacheKey, lockHash, ownCrates, parseCargoLockChecksums, pruneTargetCacheDirs, verifyCargoCrateCache, writeTargetCacheMarker } from "../tools/cargo-cache.mjs";
// @ts-ignore: a plain JavaScript module
import { captureAndVerifyKeychainPassword, notifyKeychainPrompt, parseCodesigningIdentities, parseKeychainList, preflightMacSigningCert, resolveKeychainSigningIdentity, unlockKeychainViaInteractive, verifyInstalledAppCert, verifyMacCertMatch, withSigningKeychain } from "../tools/mac-keychain.mjs";
// @ts-ignore: a plain JavaScript module
import { MIN_FREE_DISK_BYTES, appsOf, assertDedicatedReleaseGradleHome, assertEmptyOrNewDir, buildHere, buildOnWindows, checkMacGradleToolchain, checkPowerStatus, configProblems, desktopAppsForVerify, expectedPrimaryFiles, extractCleanArchive, fetchedProblems, formatReleaseMetrics, isGradleApp, isMultiApp, isSafeRemoteBuildDir, loadConfig, rehearse, remoteHasCrates, remoteScript, removeOnWindows, runPreflight, runStep, startStep, stepsOf, targetCacheName } from "../tools/release-build.mjs";
// @ts-ignore: a plain JavaScript module
import { uploadDraftRelease, writeChecksums } from "../tools/release-files.mjs";
// @ts-ignore: a plain JavaScript module
import { isLink, removeBuildFolder, removeWithoutFollowing, unlinkLink } from "../tools/remove-build-folder.mjs";

const at = (path: string) => fileURLToPath(new URL(path, import.meta.url));
const tool = at("../tools/release-build.mjs");
const temp = () => mkdtempSync(join(tmpdir(), "ks-own-build-"));
const hex = (s: string) => createHash("sha256").update(s).digest("hex");
const cargoApp = loadConfig(at("own-build/cargo-app.json"));
const tauriApp = loadConfig(at("own-build/tauri-app.json"));
const gradleApp = loadConfig(at("own-build/gradle-app.json"));
const multiApp = loadConfig(at("own-build/multi-app.json"));
const posix = { skip: process.platform === "win32" };
function write(path: string, text: string) { mkdirSync(dirname(path), { recursive: true }); writeFileSync(path, text); }

const LOCK = `version = 4

[[package]]
name = "app"
version = "1.2.0"

[[package]]
name = "dep"
version = "1.0.0"
source = "registry+https://github.com/rust-lang/crates.io-index"
checksum = "${hex("dep-bytes")}"

[[package]]
name = "ks-utility"
version = "0.0.0"
source = "git+https://github.com/kslabs-apps/ks-core?tag=v0.36.0#3d4e778"

[[package]]
name = "other-git"
version = "2.0.0"
source = "git+https://github.com/someone/other#abc"
`;

test("an app's release-build.json is checked, line by line", () => {
  for (const good of [cargoApp, tauriApp]) assert.deepEqual(configProblems(good), []);
  const bad = (change: (c: any) => void) => { const c = structuredClone(cargoApp); change(c); return configProblems(c).join("; "); };
  assert.match(bad((c) => { c.app = "../x"; }), /^app:/);
  // These end up in a path or a command, here and on the Windows PC.
  for (const path of ["../x", "a/../b", "a/..", "...", "/x", "C:\\x", "C:/x", "a b", "a'b", "a;b", "$x", "a/", "a//b", "a`b", "a\nb", "", 1]) {
    assert.match(bad((c) => { c.target = path; }), /^target: a plain path/, String(path));
    assert.match(bad((c) => { c.cargo.lock = path; }), /^cargo\.lock: a plain path/, String(path));
    assert.match(bad((c) => { c.cargo.config = path; }), /^cargo\.config: a plain path/, String(path));
    assert.match(bad((c) => { c.steps.prepare[0].in = path; }), /prepare\[0\]\.in: a plain path/, String(path));
  }
  for (const app of ["{target}/../x.app", "/tmp/x.app", "{target}/$x.app", "{out}/x.app", "x"]) assert.match(bad((c) => { c.mac.bundle.prod = app; }), /^mac\.bundle\.prod: /, app);
  for (const target of ["target", "shared/src-tauri/target", ".build/target-1"]) assert.equal(bad((c) => { c.target = target; }), "");
  assert.match(bad((c) => { c.files.mac.prod = "app.dmg"; }), /files\.mac\.prod: a file name with \{version\}/);
  assert.match(bad((c) => { c.mac.installed = "/tmp/x.app"; }), /mac\.installed/);
  assert.match(bad((c) => { c.steps.linux = []; }), /steps\.linux: not one of/);
  assert.match(bad((c) => { c.steps.compile = []; }), /at least one step/);
  assert.match(bad((c) => { c.steps.prepare[0].when = "dev"; }), /prepare\[0\]\.when: unknown/);
  assert.match(bad((c) => { c.steps.prepare[0].run = "npm ci"; }), /a list of words/);
  assert.match(bad((c) => { c.steps.prepare[0].run = ["x", "{nope}"]; }), /unknown placeholder \{nope\}/);
  assert.match(bad((c) => { c.steps["mac.package"][0].run.push("{identity}"); }), /for mac\.sign only/);
  assert.match(bad((c) => { c.extra = 1; }), /extra: unknown/);
  assert.match(bad((c) => { c.steps.compile[0].beside = []; }), /compile\[0\]\.beside: the names/);
  assert.match(bad((c) => { c.steps.compile[0].beside = ["../x.exe"]; }), /compile\[0\]\.beside: the names/);
  assert.match(bad((c) => { c.steps.prepare[0].beside = ["x.exe"]; }), /prepare\[0\]\.beside: .*in a compile step/);
  assert.match(bad((c) => { c.steps.compile[0].beside = ["app.exe"]; }), /no step makes the app itself for windows prod/);
  assert.equal(configProblems(gradleApp).length, 0);
  assert.deepEqual(expectedPrimaryFiles(gradleApp, "mac-v1.9.0"), ["sample-beam-v1.9.0-macos-arm64.dmg"]);
  assert.deepEqual(expectedPrimaryFiles(gradleApp, "windows-v1.9.0"), ["sample-beam-v1.9.0-windows-x64.msi"]);
  assert.match(bad((c) => { c.submodules = "yes"; }), /submodules: true or false/);
  assert.match(bad((c) => { c.gradle = true; }), /gradle: an object/);
  assert.match(bad((c) => { c.gradle = { extra: true }; }), /gradle\.extra: unknown/);
  assert.match(bad((c) => { c.gradle = { isolatedHome: "yes" }; }), /gradle\.isolatedHome: true or false/);
  assert.match(bad((c) => { c.cargo.cleanOwn = "no"; }), /cargo\.cleanOwn: true or false/);
  assert.match(bad((c) => { c.mac.firstSigned = { version: "1.9", previousVersion: "1.8.1", reason: "r" }; }), /mac\.firstSigned\.version: X\.Y\.Z/);
  assert.match(bad((c) => { c.mac.firstSigned = { version: "1.9.0", previousVersion: "bad", reason: "r" }; }), /mac\.firstSigned\.previousVersion: X\.Y\.Z/);
  assert.match(bad((c) => { c.mac.firstSigned = { version: "1.9.0", previousVersion: "1.8.1", reason: "  " }; }), /mac\.firstSigned\.reason/);
  assert.match(bad((c) => { c.mac.firstSigned = { version: "1.9.0", previousVersion: "1.8.1", reason: "r", permanent: true }; }), /mac\.firstSigned\.permanent: unknown/);
  assert.deepEqual(configProblems(null), ["it is not an object"]);
  assert.throws(() => loadConfig(join(temp(), "none.json")), /cannot be read/);
});

test("steps are chosen by system and variant, and filled in", () => {
  const compile = (platform: string, variant: string) => stepsOf(tauriApp, "compile", { platform, variant }).map((s: any) => s.run.join(" "));
  assert.deepEqual(compile("windows", "prod"), ["npm run tauri build -- --bundles nsis"]);
  assert.match(compile("mac", "dev")[0], /--bundles app .*ks-selftest/);
  assert.equal(stepsOf(tauriApp, "prepare", { platform: "windows", variant: "prod", warm: true }).length, 1, "warming sets no version");
  assert.deepEqual(stepsOf(cargoApp, "windows.package", { platform: "windows", variant: "dev" }, { variant: "dev", file: "C:/o/a b.msi", out: "C:/o", target: "C:/t" })[0].run.at(-1), "C:/o/a b.msi");
  assert.throws(() => stepsOf(cargoApp, "mac.sign", { platform: "mac", variant: "prod" }, {}), /\{bundle\} has no value/);
  assert.deepEqual(expectedPrimaryFiles(cargoApp, "v1.2.0"), ["sample-code-v1.2.0-macos-arm64.dmg", "sample-code-v1.2.0-windows-x64.msi"]);
  assert.deepEqual(expectedPrimaryFiles(cargoApp, "windows-v1.2.0"), ["sample-code-v1.2.0-windows-x64.msi"]);
  assert.deepEqual(expectedPrimaryFiles(cargoApp, "v1.2.0", "mac", "dev"), ["sample-code-dev-1.2.0-macos-arm64.dmg"]);
  assert.throws(() => expectedPrimaryFiles(cargoApp, "android-v1.2.0"), /invalid release tag/);
});

test("a dirty tree, a commit that is not pushed, a low battery and a full disk stop a build", () => {
  const base = { repoDir: ".", commit: "a".repeat(40), isDirty: false, isPushed: true, powerStatus: { onAc: true, batteryPercent: 100 }, freeDiskBytes: MIN_FREE_DISK_BYTES };
  const problems = (more: object) => runPreflight({ ...base, ...more }).problems.join();
  assert.equal(problems({}), "");
  assert.match(problems({ isDirty: true }), /dirty/);
  assert.match(problems({ isPushed: false }), /not pushed/);
  assert.match(problems({ freeDiskBytes: MIN_FREE_DISK_BYTES - 1 }), /free disk/);
  assert.equal(problems({ powerStatus: { onAc: false, batteryPercent: 50 } }), "");
  assert.match(problems({ powerStatus: { onAc: false, batteryPercent: 49 } }), /49%/);
  assert.equal(checkPowerStatus({ onAc: false, batteryPercent: null }).ok, false);
  const dir = temp();
  assert.doesNotThrow(() => assertEmptyOrNewDir(dir));
  writeFileSync(join(dir, "old"), "x");
  assert.throws(() => assertEmptyOrNewDir(dir), /non-empty/);
});

test("the crates are checked against Cargo.lock, in a Cargo folder of their own", () => {
  assert.throws(() => assertDedicatedReleaseCargoHome(join(homedir(), ".cargo")), /development Cargo folder/);
  assert.throws(() => assertDedicatedReleaseCargoHome("C:\\Users\\x\\.cargo\\"), /development Cargo folder/);
  assert.deepEqual([...parseCargoLockChecksums(LOCK)], [["dep-1.0.0.crate", hex("dep-bytes")]]);
  assert.deepEqual(ownCrates(LOCK), ["app@1.2.0", "ks-utility@0.0.0"], "the app's and the suite's, never other people's");
  const home = temp(), crate = join(home, "registry", "cache", "index", "dep-1.0.0.crate");
  write(crate, "dep-bytes");
  write(join(dirname(crate), "old-0.1.0.crate"), "old");
  assert.match(verifyCargoCrateCache(home, LOCK).problems.join(), /old-0\.1\.0/);
  const checked = verifyCargoCrateCache(home, LOCK, { pruneStale: true });
  assert.deepEqual([checked.ok, checked.verifiedCount, checked.prunedCount], [true, 1, 1]);
  writeFileSync(crate, "changed");
  assert.match(verifyCargoCrateCache(home, LOCK).problems.join(), /checksum mismatch/);
  assert.equal(verifyCargoCrateCache(temp(), LOCK).ok, false, "nothing checked is not a pass");
});

test("kept code has another folder for everything that changes the result, and the two newest stay", () => {
  const base = { cargoLock: LOCK, rustcVersion: "rustc 1.99", cargoConfig: "[build]", cargoToml: "[profile.release]\nlto = true\n", build: "b", variant: "prod" };
  const key = (more = {}) => computeTargetCacheKey({ ...base, ...more });
  assert.match(key(), /^v1-prod-[0-9a-f]{16}$/);
  const other = [{ variant: "dev" }, { cargoLock: `${LOCK}#` }, { rustcVersion: "rustc 2.0" }, { cargoConfig: "" }, { cargoToml: "[profile.release]\nlto = false\n" }, { build: "c" }].map(key);
  assert.equal(new Set([key(), ...other]).size, 7);
  assert.equal(key({ cargoToml: "[package]\nversion = \"9.9.9\"\n[profile.release]\nlto = true\n" }), key(), "a new version alone keeps the code");
  const src = temp();
  write(join(src, "Cargo.lock"), LOCK);
  write(join(src, "Cargo.toml"), "[package]\n");
  assert.notEqual(targetCacheName(cargoApp, src, "windows", "prod", "r"), targetCacheName({ ...cargoApp, steps: { ...cargoApp.steps, compile: [{ run: ["cargo", "build"] }] } }, src, "windows", "prod", "r"), "other build steps, another folder");

  const root = temp(), names = [1, 2, 3].map((n) => `v1-prod-${`${n}`.repeat(16)}`);
  names.forEach((name, i) => writeTargetCacheMarker(join(root, name), { key: name, variant: "prod", now: `2026-12-2${i}T00:00:00Z` }));
  for (const foreign of ["v1-prod-4444444444444444", "mine"]) mkdirSync(join(root, foreign));
  writeTargetCacheMarker(join(root, `v1-dev-${"5".repeat(16)}`), { key: "x", variant: "dev" });
  assert.deepEqual(pruneTargetCacheDirs(root, "prod", { keep: 2, activeName: names[2] }).pruned, [names[0]]);
  assert.equal(readdirSync(root).length, 5, "another variant's and foreign folders stay");
});

/** A folder as `build` hands it to one computer. */
function workFolder(variant: string, more: object = {}, config: any = cargoApp) {
  const root = temp(), cargoHome = temp();
  write(join(root, "src", config.cargo.lock), LOCK);
  write(join(root, "src", config.cargo.manifest), "[package]\nname = \"app\"\n[profile.release]\nlto = true\n");
  write(join(cargoHome, "registry", "cache", "index", "dep-1.0.0.crate"), "dep-bytes");
  write(join(cargoHome, "registry", "src", "index", "dep-1.0.0", "tampered.rs"), "x");
  return { root, cargoHome, job: { config, platform: "windows", variant, version: "1.3.0", commit: "c".repeat(40), repo: "o/app", cargoHome, warm: false, previous: false, ...more } };
}

/** The app's own steps of a build: what npm, cargo, sh and node would leave behind. */
function appSteps(root: string, log: string[]) {
  return (platform: string, argv: string[], options: any) => {
    log.push(argv.join(" "));
    const release = join(options.env.CARGO_TARGET_DIR, "release");
    if (argv[0] === "nice" && argv.includes("voice")) { write(join(release, "voice.exe"), "engine"); write(join(release, "deps", "libspeech.rlib"), "third-party"); }
    if (argv[0] === "cargo" && argv[1] === "build") { write(join(release, "app.exe"), "program"); write(join(release, "deps", "libdep.rlib"), "third-party"); }
    // The packaging scripts read the program from the repository's own target folder.
    if (/make-msi|make-dmg/.test(argv.join())) write(argv.at(-1)!, `package of ${readFileSync(join(root, "src", "target", "release", "app.exe"), "utf8")}`);
    if (/pack-archives/.test(argv.join())) write(join(root, "out", "extra-1.3.0.zip"), "extra");
  };
}

test("Windows: our own code is always new, other people's is kept, and the link never takes it along", async () => {
  const cache = temp(), log: string[] = [];
  const build = async (variant = "prod") => {
    const w = workFolder(variant, { targetCacheRoot: cache });
    log.length = 0;
    const verified: string[][] = [];
    const exec = (cmd: string, args: string[]) => { if (cmd === "rustc") return "rustc 1.99"; verified.push(args); return ""; };
    const run = appSteps(w.root, log), result = await buildHere(w.root, w.job, { run, start: async (...a: [string, string[], any]) => run(...a), exec });
    return { ...w, result, verified };
  };
  const first = await build();
  assert.deepEqual([first.result.targetCache.enabled, first.result.targetCache.hit], [true, false]);
  assert.ok(!log.some((l) => l.startsWith("cargo clean")), "nothing to clean yet");
  assert.ok(!existsSync(join(first.cargoHome, "registry", "src")), "unpacked sources are made again from the checked crates");
  assert.deepEqual(readdirSync(join(first.root, "out")).sort(), ["extra-1.3.0.zip", "sample-code-v1.3.0-windows-x64.msi"]);
  assert.equal(readFileSync(join(first.root, "out", "sample-code-v1.3.0-windows-x64.msi"), "utf8"), "package of program");
  assert.match(readFileSync(join(first.root, "sums.txt"), "utf8"), new RegExp(`^${hex("extra")}  extra-1\\.3\\.0\\.zip\n`));
  assert.ok(!existsSync(join(first.root, "src", "target", "release")), "the link is gone");
  const kept = join(cache, first.result.targetCache.key);
  assert.equal(readFileSync(join(kept, "release", "deps", "libdep.rlib"), "utf8"), "third-party");
  assert.deepEqual([readFileSync(join(kept, "release", "voice.exe"), "utf8"), existsSync(join(kept, "release", "deps", "libspeech.rlib")), existsSync(join(kept, "beside", "release", "deps", "libspeech.rlib"))], ["engine", false, true], "the program is beside the app, what it was made from in its own folder");
  assert.deepEqual(first.result.programs, { "app.exe": 7, "voice.exe": 6 });
  assert.equal(readFileSync(join(first.cargoHome, CHECKED_LOCK_MARKER), "utf8"), lockHash(LOCK));
  assert.match(first.verified[0].join(" "), /identity .*--tag v1\.3\.0 --version 1\.3\.0 --only windows-x64$/);
  assert.equal(JSON.parse(readFileSync(join(first.root, "result.json"), "utf8")).sizes["extra-1.3.0.zip"], 5);

  write(join(kept, "release", "bundle", "nsis", "old-setup.exe"), "an earlier version");
  const second = await build();
  assert.equal(second.result.targetCache.hit, true);
  const order = log.map((l) => l.split(" ").slice(0, 2).join(" "));
  assert.ok(order.indexOf("cargo clean") > order.indexOf("npm ci") && order.indexOf("cargo clean") < order.indexOf("cargo build"));
  assert.equal(log.filter((l) => l === "cargo clean --release --manifest-path Cargo.toml -p app@1.2.0 -p ks-utility@0.0.0").length, 2, "in the app's folder and in the one beside it");
  assert.ok(!existsSync(join(kept, "release", "bundle")), "no package of an earlier version can be picked up");
  const dev = await build("dev");
  assert.notEqual(dev.result.targetCache.key, first.result.targetCache.key, "production and DEV share nothing");
  assert.match(dev.verified[0].join(" "), /--report$/);
});

test("Windows: warming compiles only, and a step that fails is named and leaves no link", async () => {
  const cache = temp(), log: string[] = [];
  const exec = () => "rustc 1.99";
  const warm = workFolder("prod", { targetCacheRoot: cache, warm: true });
  const compile = (run: any) => ({ run, start: async (...a: any[]) => run(...a), exec });
  await buildHere(warm.root, warm.job, compile(appSteps(warm.root, log)));
  assert.deepEqual(log.map((l) => l.split(" ")[0]), ["npm", "cargo", "nice"]);
  const w = workFolder("prod", { targetCacheRoot: cache });
  const run = appSteps(w.root, log);
  await assert.rejects(buildHere(w.root, w.job, compile((p: string, argv: string[], o: any) => { if (/make-msi/.test(argv.join())) throw new Error("light.exe failed"); run(p, argv, o); })), /light\.exe/);
  const result = JSON.parse(readFileSync(join(w.root, "result.json"), "utf8"));
  assert.deepEqual(result.stop, { step: "windows.package-2", reason: "light.exe failed" });
  assert.ok(!existsSync(join(w.root, "src", "target", "release")) && existsSync(join(cache, result.targetCache.key, TARGET_CACHE_MARKER)));
  // Also a link that leads nowhere by then.
  const lost = workFolder("prod", { targetCacheRoot: temp() }), link = join(lost.root, "src", "target", "release");
  await assert.rejects(buildHere(lost.root, lost.job, compile((p: string, argv: string[], o: any) => { if (!/make-msi/.test(argv.join())) return appSteps(lost.root, log)(p, argv, o); assert.ok(isLink(link)); rmSync(realpathSync(link), { recursive: true }); throw new Error("stopped"); })), /stopped/);
  assert.ok(!isLink(link));
  const none = workFolder("prod");
  await assert.rejects(buildHere(none.root, none.job, compile((p: string, argv: string[], o: any) => { if (!/make-msi/.test(argv.join())) appSteps(none.root, log)(p, argv, o); })), /the steps made no sample-code-v1\.3\.0-windows-x64\.msi/);
});

test("Windows: the app and what is beside it compile at the same time, and a failure of either stops the build after both ended", async () => {
  const go = async (fail: string) => {
    const w = workFolder("prod"), log: string[] = [], done: string[] = [], run = appSteps(w.root, log), at: Record<string, any> = {};
    let running = 0, most = 0;
    const start = async (platform: string, argv: string[], options: any) => {
      const name = argv.at(-1) === "app" ? "app" : "voice";
      at[name] = { argv, target: options.env.CARGO_TARGET_DIR };
      most = Math.max(most, ++running);
      await new Promise((r) => setTimeout(r, name === fail ? 5 : 40));
      running--;
      done.push(name);
      if (name === fail) throw new Error(`${name} does not compile`);
      run(platform, argv, options);
    };
    const error = await buildHere(w.root, w.job, { run, start, exec: () => "" }).then(() => "", (e: Error) => e.message);
    return { error, most, at, log, done: done.sort(), result: JSON.parse(readFileSync(join(w.root, "result.json"), "utf8")) };
  };
  const good = await go("");
  assert.deepEqual([good.error, good.most], ["", 2]);
  assert.deepEqual(good.at.voice.argv.slice(0, 4), ["nice", "-n", "19", "cargo"], "it gets only the processor time that the app leaves");
  assert.equal(good.at.app.argv[0], "cargo");
  assert.equal(good.at.voice.target, `${good.at.app.target}/beside`);
  assert.ok(good.result.steps["compile-1"] >= 0 && good.result.steps["compile-2"] >= 0 && good.result.seconds >= 0);
  for (const [name, stop] of [["app", "compile-1"], ["voice", "compile-2"]]) {
    const bad = await go(name);
    assert.deepEqual([bad.error, bad.result.stop.step, bad.done], [`${name} does not compile`, stop, ["app", "voice"]]);
    assert.ok(!bad.log.some((l) => /make-msi/.test(l)), "nothing is packed");
  }
});

test("Windows: an app without extra programs compiles as before, in one folder and without another priority", async () => {
  const cache = temp(), log: string[] = [];
  const build = () => {
    const w = workFolder("prod", { targetCacheRoot: cache, config: tauriApp }, tauriApp);
    log.length = 0;
    const run = (_: string, argv: string[], options: any) => {
      log.push(argv.join(" "));
      if (argv.includes("tauri")) write(join(options.env.CARGO_TARGET_DIR, "release", "bundle", "nsis", "x-setup.exe"), "setup");
      if (argv[0] === "sh") write(argv.at(-1)!, readFileSync(join(w.root, "src", "shared/src-tauri/target/release/bundle/nsis/x-setup.exe"), "utf8"));
    };
    return buildHere(w.root, w.job, { run, start: () => assert.fail("nothing runs beside the app"), exec: () => "rustc 1.99" });
  };
  const first = await build();
  assert.deepEqual(log.map((l) => l.split(" ")[0]), ["npm", "node", "npm", "sh"]);
  assert.deepEqual(readdirSync(join(cache, first.targetCache.key)).sort(), [TARGET_CACHE_MARKER, "release"]);
  const second = await build();
  assert.equal(second.targetCache.hit, true);
  assert.equal(log.filter((l) => l.startsWith("cargo clean")).length, 1);
  assert.deepEqual(second.sizes, { "sample-forge-v1.3.0-windows-x64-setup.exe": 5 });
});

test("the crates are uploaded again unless the PC checked them for this very Cargo.lock", async () => {
  const ask = (exec: any, home = "C:/home/a") => remoteHasCrates("pc", home, LOCK, exec);
  assert.equal(ask(() => `${lockHash(LOCK)}\r\n`), true);
  for (const answer of ["", hex("another")]) assert.equal(ask(() => answer), false);
  assert.equal(ask(() => { throw new Error("ssh failed"); }), false);
  assert.throws(() => ask(() => "", "C:/x'; rm"), /not a plain folder/);
  // Crates that do not match leave no word that they are there.
  const w = workFolder("prod");
  write(join(w.cargoHome, CHECKED_LOCK_MARKER), lockHash(LOCK));
  write(join(w.cargoHome, "registry", "cache", "index", "dep-1.0.0.crate"), "changed");
  await assert.rejects(buildHere(w.root, w.job, { exec: () => "" }), /checksum mismatch/);
  assert.ok(!existsSync(join(w.cargoHome, CHECKED_LOCK_MARKER)));
});

test("a step runs in its folder with its words unchanged", async () => {
  const dir = temp(), file = join(dir, "a b.txt");
  runStep(process.platform === "win32" ? "windows" : "mac", ["sh", "-c", 'printf %s "$1" > "$2"', "_", 'two words "and" $quotes', "a b.txt"], { cwd: dir });
  assert.equal(readFileSync(file, "utf8"), 'two words "and" $quotes');
  runStep("windows", ["npm", "--version"], { cwd: dir, stdio: "ignore" });
  // The way of what is compiled beside the app, with the lower priority.
  await startStep("windows", ["nice", "-n", "19", "sh", "-c", 'printf %s "$1" > "$2"', "_", 'again "and" $quotes', "a b.txt"], { cwd: dir });
  assert.equal(readFileSync(file, "utf8"), 'again "and" $quotes');
  await assert.rejects(startStep("windows", ["sh", "-c", "exit 3"], { cwd: dir }), /Command failed: sh -c exit 3/);
});

const SHA1 = "12".repeat(20), SHA256 = "ab".repeat(32);
const colons = (s: string) => s.match(/../g)!.join(":").toUpperCase();
/** macOS's security, codesign and openssl, with one certificate. */
const keys = (log: string[], { app = SHA256, valid = true } = {}) => (cmd: string, args: string[]) => {
  log.push([basename(cmd), ...args].join(" "));
  if (cmd === "security" && args[0] === "list-keychains" && !args.includes("-s")) return '    "/Users/a/login.keychain-db"\n';
  if (cmd === "security" && args[0] === "find-identity") return args.includes("-v") && !valid ? "     0 valid identities found\n" : `  1) ${SHA1.toUpperCase()} "Suite signing"\n`;
  if (cmd === "security" && args[0] === "find-certificate") return "-----BEGIN CERTIFICATE-----\nMIIB\n-----END CERTIFICATE-----\n";
  if (cmd === "codesign" && args[1]?.startsWith("--extract-certificates=")) { writeFileSync(`${args[1].split("=")[1]}0`, "der"); return ""; }
  if (cmd === "openssl") return `x Fingerprint=${colons(args.includes("-sha1") ? SHA1 : args.includes("DER") ? app : SHA256)}\n`.replace("x ", args.includes("-sha1") ? "SHA1 " : "SHA256 ");
  if (cmd.endsWith("PlistBuddy")) return "1.3.0\n";
  return "";
};

test("the keychain is open only while signing, with three tries, and always locked again", posix, () => {
  const file = join(temp(), "ks-release.keychain-db");
  writeFileSync(file, "x");
  assert.deepEqual(parseKeychainList('    "/a/login.keychain-db"\n    "/a/b c.keychain-db"\n'), ["/a/login.keychain-db", "/a/b c.keychain-db"]);
  const log: string[] = [];
  let tries = 0;
  const closed = ["security list-keychains -d user -s /Users/a/login.keychain-db", `security lock-keychain ${file}`];
  assert.equal(withSigningKeychain(file, () => "signed", { exec: keys(log), unlock: () => { if (++tries < 3) throw new Error("wrong password"); } }), "signed");
  assert.equal(tries, 3);
  assert.deepEqual(log.slice(-2), closed);
  assert.throws(() => withSigningKeychain(file, () => "never", { exec: keys(log), unlock: () => { throw new Error("wrong password"); } }), /wrong password/);
  assert.deepEqual(log.slice(-2), closed);
  assert.throws(() => withSigningKeychain(file, () => { throw new Error("codesign failed"); }, { exec: keys(log), unlock: () => {} }), /codesign failed/);
  assert.deepEqual(log.slice(-2), closed);
});

// issue: KU-093
test("upfront keychain check uses security -i stdin only, re-locks immediately, alerts outside tests, and zeroes buffers", posix, async () => {
  const file = join(temp(), "ks-release.keychain-db");
  writeFileSync(file, "x");
  const execLog: string[] = [];
  const stdinPayloads: string[] = [];
  let alerts = 0;

  const secret = 'pa"ss\\word';
  let capturedInputRef: Buffer | null = null;
  const verifiedBuf = await captureAndVerifyKeychainPassword(file, {
    exec: (cmd: string, args: string[]) => {
      execLog.push([basename(cmd), ...args].join(" "));
      assert.ok(!args.includes("-p"), "password must never be passed via -p argv");
      assert.ok(!args.join(" ").includes(secret), "password must never appear in argv");
      return "";
    },
    spawnInteractive: (buf: Buffer) => {
      capturedInputRef = buf;
      stdinPayloads.push(buf.toString("utf8"));
      return "";
    },
    prompt: async () => Buffer.from(secret, "utf8"),
    alert: () => { alerts++; },
  });

  assert.equal(alerts, 1);
  assert.equal(stdinPayloads.length, 1);
  assert.equal(
    stdinPayloads[0],
    `unlock-keychain -p "pa\\"ss\\\\word" "${file}"\nlock-keychain "${file}"\n`,
  );
  assert.ok(capturedInputRef!.every((b: number) => b === 0), "stdin buffer must be zeroed after verification");
  assert.deepEqual(execLog, [`security lock-keychain ${file}`], "must also ensure keychain is locked in finally");
  assert.equal(verifiedBuf.toString("utf8"), secret);
  verifiedBuf.fill(0);

  // Control characters / newlines rejected and buffer zeroed.
  let badBuf: Buffer | null = null;
  await assert.rejects(
    captureAndVerifyKeychainPassword(file, {
      maxAttempts: 1,
      prompt: async () => { badBuf = Buffer.from("abc\ndef", "utf8"); return badBuf; },
      spawnInteractive: () => { throw new Error("must not invoke security -i"); },
      alert: () => {},
    }),
    /control characters/,
  );
  assert.ok(badBuf!.every((b: number) => b === 0), "rejected password buffer must be zeroed");

  // Failure during interactive unlock zeroes temporary stdin buffer and still locks keychain.
  const failExecLog: string[] = [];
  let failInputRef: Buffer | null = null;
  assert.throws(() => {
    unlockKeychainViaInteractive(file, Buffer.from("wrong", "utf8"), {
      relockImmediately: true,
      exec: (cmd: string, args: string[]) => { failExecLog.push([basename(cmd), ...args].join(" ")); return ""; },
      spawnInteractive: (buf: Buffer) => { failInputRef = buf; throw new Error("security -i failed"); },
    });
  }, /security -i failed/);
  assert.ok(failInputRef!.every((b: number) => b === 0), "stdin buffer must be zeroed on failure");
  assert.deepEqual(failExecLog, [`security lock-keychain ${file}`]);

  // withSigningKeychain uses passwordBuffer via security -i stdin (no -p argv) and locks in finally.
  const signExecLog: string[] = [];
  const signInputs: string[] = [];
  const pw = Buffer.from("s3cr3t", "utf8");
  assert.equal(
    withSigningKeychain(file, () => "signed", {
      exec: (cmd: string, args: string[]) => {
        assert.ok(!args.includes("-p"));
        signExecLog.push([basename(cmd), ...args].join(" "));
        return cmd === "security" && args[0] === "list-keychains" && !args.includes("-s") ? '    "/Users/a/login.keychain-db"\n' : "";
      },
      passwordBuffer: pw,
      spawnInteractive: (buf: Buffer) => { signInputs.push(buf.toString("utf8")); return ""; },
      alert: () => { throw new Error("should not alert when pre-verified password succeeds"); },
    }),
    "signed",
  );
  assert.equal(signInputs[0], `unlock-keychain -p "s3cr3t" "${file}"\n`);
  assert.deepEqual(signExecLog.slice(-2), ["security list-keychains -d user -s /Users/a/login.keychain-db", `security lock-keychain ${file}`]);
  pw.fill(0);

  // buildHere zeroes passwordBuffer on both success and failure.
  for (const shouldFail of [false, true]) {
    const w = workFolder("prod", { platform: "mac", keychain: "k", refApp: "/Applications/Sample Code.app" });
    const secretBuf = Buffer.from("ephemeral-pw", "utf8");
    const sign = (_: string, fn: (path: string) => unknown, opts: any) => {
      assert.equal(opts?.passwordBuffer, secretBuf);
      if (shouldFail) throw new Error("sign boom");
      return fn("/k");
    };
    const run = appSteps(w.root, []);
    if (shouldFail) {
      await assert.rejects(buildHere(w.root, w.job, { sign, exec: keys([]), run, passwordBuffer: secretBuf }), /sign boom/);
    } else {
      await buildHere(w.root, w.job, { sign, exec: keys([]), run, passwordBuffer: secretBuf });
    }
    assert.ok(secretBuf.every((b) => b === 0), `passwordBuffer must be zeroed (shouldFail=${shouldFail})`);
  }

  // notifyKeychainPrompt skips under NODE_TEST_CONTEXT and spawns detached afplay + osascript on macOS otherwise.
  const spawned: string[] = [];
  const fakeSpawn = (cmd: string, args: string[], opts: any) => {
    spawned.push(`${cmd}:${opts.detached}:${opts.stdio}`);
    assert.ok(args.length > 0);
    return { on() {}, unref() {} };
  };
  assert.equal(notifyKeychainPrompt("ks-release", { spawnFn: fakeSpawn, env: { NODE_TEST_CONTEXT: "child" }, platform: "darwin" }), false);
  assert.equal(spawned.length, 0);
  assert.equal(notifyKeychainPrompt("ks-release", { spawnFn: fakeSpawn, env: {}, platform: "darwin" }), true);
  assert.deepEqual(spawned, ["afplay:true:ignore", "osascript:true:ignore"]);
});

test("one certificate listed twice is one, two are refused, and it must be the installed app's", posix, () => {
  const list = `  Matching identities\n  1) ${SHA1} "A"\n  Valid identities only\n  1) ${SHA1} "A"\n`;
  assert.deepEqual(parseCodesigningIdentities(list), [{ sha1: SHA1, name: "A" }]);
  assert.equal(parseCodesigningIdentities(`${list}  2) ${"34".repeat(20)} "B"\n`).length, 2);
  const dir = temp(), keychain = join(dir, "k.keychain-db"), app = join(dir, "Sample.app");
  writeFileSync(keychain, "x");
  mkdirSync(app);
  assert.equal(preflightMacSigningCert({ keychainName: keychain, refApp: app, exec: keys([], { valid: false }) }).trusted, false, "locked: only a warning before the build");
  assert.throws(() => resolveKeychainSigningIdentity(keychain, { exec: keys([], { valid: false }) }), /not trusted/);
  assert.throws(() => preflightMacSigningCert({ keychainName: keychain, refApp: app, exec: keys([], { app: "cd".repeat(32) }) }), /mismatch/);
  assert.throws(() => preflightMacSigningCert({ keychainName: join(dir, "none.keychain-db"), refApp: app }), /setup-release-keychain\.sh/);
  assert.equal(verifyMacCertMatch({ keychainCertSha256: "", installedAppCertSha256: SHA256 }).ok, false);
});

test("Mac: production signs with the certificate's SHA-1 inside the keychain, DEV without a key", posix, async () => {
  for (const variant of ["prod", "dev"]) {
    const w = workFolder(variant, { platform: "mac", keychain: "k", refApp: "/Applications/Sample Code.app" });
    const log: string[] = [];
    let open = false;
    const run = appSteps(w.root, []);
    const sign = (_: string, fn: (path: string) => unknown) => { open = true; try { return fn("/k"); } finally { open = false; } };
    await buildHere(w.root, w.job, { sign, exec: keys([]), run: (p: string, argv: string[], o: any) => { log.push(`${open ? "open" : "closed"} ${argv[1]} ${argv.at(-1)}`); run(p, argv, o); } });
    const signing = log.filter((l) => /sign-app|verify-signed|pack-archives/.test(l));
    assert.deepEqual(signing.map((l) => l.split(" ").at(-1)), Array(3).fill(variant === "prod" ? SHA1 : "-"));
    assert.ok(log.every((l) => l.startsWith("open") === (variant === "prod" && signing.includes(l))), "nothing else runs while the key is open");
  }
});

test("the Windows PC gets one bundle, a failed build still cleans up, and only build folders are removed", posix, () => {
  assert.ok(isSafeRemoteBuildDir("C:/ks-release-build/sample-code-prod-1.3.0-abcdef123456-1700000000000"));
  for (const bad of ["C:/ks-release-build", "C:/Users/x", "C:/ks-release-build/../x", "C:/ks-release-build/a-prod-1.3.0-abcdef123456-1/.."]) assert.equal(isSafeRemoteBuildDir(bad), false, bad);
  const script = remoteScript("C:/ks-release-build/sample-code-prod-1.3.0-abcdef123456-1700000000000");
  assert.ok(!script.includes("\r"));
  assert.equal(spawnSync("bash", ["-n"], { input: script }).status, 0);

  const go = (fail: boolean, stuck = false) => {
    const root = temp(), log: string[] = [], sent: string[] = [];
    write(join(root, "stage", "src", "Cargo.lock"), LOCK);
    const exec = (cmd: string, args: string[], options: any) => {
      log.push([cmd, ...args].join(" "));
      if (/^node /.test(args[1])) { sent.push(options.input); if (stuck) throw new Error("ssh: exit 1\nmore"); }
      if (cmd === "ssh" && /bash\.exe/.test(args[1]) && fail) throw new Error("exit 1");
      if (cmd === "scp" && /sums\.txt$/.test(args[1])) writeFileSync(args[1], `${hex("msi")}  a.msi\n`);
      if (cmd === "scp" && /\/out\/\*$/.test(args[0])) writeFileSync(join(args[1], "a.msi"), "msi");
      return "";
    };
    const job = { config: cargoApp, variant: "prod", version: "1.3.0", commit: "abcdef123456".padEnd(40, "0"), host: "pc", winCargoHome: "C:/home/a", winTargetCacheRoot: "C:/cache/a", warm: false };
    let error = "";
    try { buildOnWindows(root, job, exec); } catch (e) { error = (e as Error).message; }
    return { root, log, error, sent };
  };
  const ok = go(false);
  assert.equal(ok.error, "");
  assert.equal(readFileSync(join(ok.root, "out", "a.msi"), "utf8"), "msi");
  assert.ok(!existsSync(join(ok.root, "bundle.tar")));
  assert.deepEqual(Object.keys(JSON.parse(readFileSync(join(ok.root, "result.json"), "utf8")).transfer), ["upload", "remote", "fetch"]);
  const bad = go(true);
  assert.match(bad.error, /the build on the Windows PC failed/);
  assert.ok(bad.log.some((l) => /scp .*result\.json/.test(l)), "the reason comes along");
  for (const { log, sent } of [ok, bad]) {
    assert.match(log.at(-1)!, /^ssh pc node --input-type=module - C:\/ks-release-build\/sample-code-prod-1\.3\.0-abcdef123456-\d+$/, "nothing of the app's file is in the command");
    assert.ok(!log.some((l) => /Remove-Item|rmdir/.test(l)), "PowerShell 5 follows a junction");
    assert.match(sent[0], /\nremoveBuildFolder\(process\.argv\[2\]\);\n$/);
  }
  const warned: string[] = [], error = console.error;
  console.error = (line: string) => { warned.push(line); };
  try { assert.equal(go(false, true).error, "", "the package is there all the same"); } finally { console.error = error; }
  assert.match(warned.join("\n"), /^WARNING: C:\/ks-release-build\/sample-code-prod-\S+ may still be on the Windows PC \(ssh: exit 1\)\. Remove it by hand, the link src\/target\/release first/);
  assert.throws(() => removeOnWindows("pc", "C:/ks-release-target-cache/a", () => assert.fail("asked")), /not a build folder/);
  const dir = temp();
  writeFileSync(join(dir, "a.msi"), "changed");
  writeFileSync(join(dir, "b.msi"), "x");
  assert.deepEqual(fetchedProblems(dir, `${hex("msi")}  a.msi\n${hex("c")}  c.zip\n`).map((p: string) => p.slice(0, 5)), ["b.msi", "a.msi", "c.zip"]);
  assert.equal(fetchedProblems(dir, "").length, 1);
});

test("a build folder goes with its links, and what is behind them stays", () => {
  const root = temp(), kept = join(root, "kept"), dir = join(root, "builds", "one");
  const link = (to: string, from: string) => { mkdirSync(dirname(from), { recursive: true }); symlinkSync(to, from, process.platform === "win32" ? "junction" : "dir"); };
  write(join(kept, "deps", "libdep.rlib"), "third-party");
  write(join(dir, "src", "a.txt"), "x");
  chmodSync(join(dir, "src", "a.txt"), 0o444);
  link(kept, join(dir, "src", "target", "release"));
  link(join(kept, "deps"), join(dir, "deep", "er", "another"));
  link(join(root, "nowhere"), join(dir, "src", "broken"));
  removeWithoutFollowing(dir);
  assert.ok(!existsSync(dir));
  assert.equal(readFileSync(join(kept, "deps", "libdep.rlib"), "utf8"), "third-party");
  assert.doesNotThrow(() => removeWithoutFollowing(dir), "nothing there any more");
  // A name that leads elsewhere is not our folder.
  link(kept, dir);
  assert.throws(() => removeWithoutFollowing(dir), /is a link; nothing was removed/);
  link(kept, join(root, "through"));
  assert.throws(() => removeWithoutFollowing(join(root, "through", "deps")), /is a link; nothing was removed/);
  assert.ok(existsSync(join(kept, "deps", "libdep.rlib")));
  assert.throws(() => removeBuildFolder(kept), /not a build folder/);
  // One link: also when it leads nowhere, and never a real folder.
  link(join(root, "nowhere"), join(root, "lost"));
  assert.ok(isLink(join(root, "lost")) && !existsSync(join(root, "lost")));
  unlinkLink(join(root, "lost"));
  assert.ok(!isLink(join(root, "lost")));
  unlinkLink(kept);
  assert.ok(existsSync(kept));
});

test("the rehearsal tries signing, the previous release, the updater and the steps after publishing, and uploads nothing", posix, () => {
  const log: string[] = [], fake = keys(log);
  const published = (tag: string) => ({ tag_name: tag, draft: false, prerelease: false, assets: expectedPrimaryFiles(cargoApp, tag).map((name: string) => ({ name, size: 3, digest: `sha256:${hex("old")}`, download_count: 4, browser_download_url: `https://github.com/o/sample-code/releases/download/${tag}/${name}` })) });
  const run = (over: (cmd: string, args: string[]) => string | null = () => null) => {
    log.length = 0;
    const bin = temp();
    writeFileSync(join(bin, "releases.json"), JSON.stringify([published("v1.2.0")]));
    writeFileSync(join(bin, "gh"), `#!/bin/sh
echo "gh $*" >> "${bin}/log"
case "$*" in
  "release download"*) while [ $# -gt 0 ]; do case "$1" in --dir|-D) dir=$2;; --pattern|-p) name=$2;; esac; shift; done; mkdir -p "$dir"; printf old > "$dir/$name";;
  *) cat "${bin}/releases.json";;
esac
`);
    chmodSync(join(bin, "gh"), 0o755);
    const exec = (cmd: string, args: string[], options: any) => {
      const own = over(cmd, args);
      if (own !== null) return own;
      if (cmd !== process.execPath && cmd !== "gh") return fake(cmd, args);
      log.push([basename(cmd), ...args.map((a) => basename(a))].join(" "));
      const r = spawnSync(cmd, args, { encoding: "utf8", env: { ...options?.env ?? process.env, PATH: `${bin}:${process.env.PATH}` } });
      if (r.status !== 0) throw new Error((r.stdout + r.stderr).trim() || `${cmd} failed`);
      return r.stdout;
    };
    const problems = rehearse({ config: cargoApp, repoDir: temp(), version: "1.3.0", platforms: ["mac", "windows"], repo: "o/sample-code", keychain: "k", refApp: "/Applications/Sample Code.app" }, { exec, sign: (_: string, fn: (p: string) => unknown) => fn("/k") });
    return { problems, gh: existsSync(join(bin, "log")) ? readFileSync(join(bin, "log"), "utf8") : "" };
  };
  const good = run();
  assert.deepEqual(good.problems, []);
  assert.doesNotMatch(good.gh, /upload|edit|create|dispatches|POST/);
  assert.ok(log.some((l) => /sign-app\.sh .*Sample Code\.app/.test(l)) && !log.some((l) => /pack-archives/.test(l)), "only the steps marked for it");
  for (const step of ["previous", "updater", "published", "baseline", "keygen", "sign"]) assert.ok(log.some((l) => l.includes(`.mjs ${step}`)), step);
  const wrong = run((cmd, args) => (cmd === "sh" && /sign-app/.test(args[0]) ? (() => { throw new Error("no identity"); })() : null));
  assert.deepEqual(wrong.problems, ["signing: no identity"], "the rest is still tried");
});

test("the record holds no path and no user name", () => {
  const line = formatReleaseMetrics({ app: "sample-code", version: "1.3.0", variant: "prod", commit: "a".repeat(40), totalSeconds: 9, results: { mac: { steps: { "mac.sign": 2 }, stop: { step: "compile-1", reason: "/Users/x/secret failed" } }, windows: {} } });
  assert.equal(JSON.parse(line).platforms.mac.stop, "compile-1");
  assert.doesNotMatch(line, /Users|\n/);
});

test("the command line: the plan, and what is missing or unknown", () => {
  const cli = (...args: string[]) => spawnSync(process.execPath, [tool, ...args], { encoding: "utf8" });
  const plan = cli("plan", "--version", "1.3.0", "--config", at("own-build/tauri-app.json"), "--platform", "windows");
  assert.equal(plan.status, 0, plan.stderr);
  assert.match(plan.stdout, /^windows prod: sample-forge-v1\.3\.0-windows-x64-setup\.exe\n  prepare: \(in shared\) npm ci\n/);
  assert.doesNotMatch(plan.stdout, /ks-selftest/);
  for (const [args, status, text] of [
    [[], 2, /usage/], [["nothing"], 2, /usage/], [["build"], 2, /missing --version/], [["verify-draft", "--tag", "v1.0.0"], 2, /missing --files/],
    [["plan", "--version", "1.3", "--config", at("own-build/tauri-app.json")], 1, /invalid version/],
    [["plan", "--version", "1.3.0", "--config", at("own-build/none.json")], 1, /cannot be read/],
    [["warm-cache", "--platform", "mac", "--config", at("own-build/tauri-app.json")], 1, /only Windows/],
  ] as [string[], number, RegExp][]) {
    const r = cli(...args);
    assert.deepEqual([r.status, text.test(r.stderr)], [status, true], `${args.join(" ")}: ${r.stderr}`);
  }
});

test("the keychain setup hands no secret to a program as an argument", () => {
  const sh = readFileSync(at("../tools/setup-release-keychain.sh"), "utf8");
  assert.doesNotMatch(sh, /security (?:create-keychain|unlock-keychain|import)[^\n]*\$/);
  for (const need of ["OPENSSL=/usr/bin/openssl", "security -i", "-T /usr/bin/codesign", "-p codeSign", "stty -echo < /dev/tty"]) assert.ok(sh.includes(need), need);
  assert.equal(readFileSync(at("../tools/windows-build-setup.ps1"))[0], 0xef, "Windows PowerShell reads the file as UTF-8 only with its mark");
});

const room = () => { const s = statfsSync(tmpdir()); return s.bavail * s.bsize; };

// The Mac's own tools read the app's version, so this one runs on a Mac only; ssh, scp and cargo are stand-ins.
test("a whole DEV build: both computers at once, and one that fails is reported with the other's end", { skip: process.platform !== "darwin" || room() < MIN_FREE_DISK_BYTES }, () => {
  const git = (...args: string[]) => { const r = spawnSync("git", args, { encoding: "utf8" }); assert.equal(r.status, 0, r.stderr); };
  const repo = temp(), bin = temp(), pc = temp(), cargoHome = temp();
  const config = {
    app: "sample", repo: "o/sample", cargo: { lock: "Cargo.lock", manifest: "Cargo.toml" }, target: "target",
    files: { mac: { prod: "sample-v{version}.dmg", dev: "sample-dev-{version}-macos-arm64.dmg" }, windows: { prod: "sample-v{version}.msi", dev: "sample-dev-{version}-windows-x64.msi" } },
    mac: { bundle: { prod: "{target}/S.app", dev: "{target}/S DEV.app" }, installed: "/Applications/Sample.app" },
    steps: {
      compile: [{ run: ["cargo", "build", "--release"] }, { run: ["cargo", "build", "--release", "-p", "extra"], platform: "windows", beside: ["extra"] }],
      "mac.bundle": [{ run: ["sh", "bundle.sh", "{bundle}", "{version}"] }],
      "mac.package": [{ run: ["cp", "target/release/program", "{file}"] }],
      "windows.package": [{ run: ["sh", "msi.sh", "{file}"] }],
    },
  };
  write(join(repo, "release-build.json"), JSON.stringify(config));
  write(join(repo, "Cargo.lock"), LOCK);
  write(join(repo, "Cargo.toml"), "[package]\n");
  write(join(repo, "msi.sh"), 'cp target/release/program "$1"\n');
  write(join(repo, "bundle.sh"), `mkdir -p "$1/Contents/MacOS"
cp /usr/bin/true "$1/Contents/MacOS/S"
printf '<plist version="1.0"><dict><key>CFBundleExecutable</key><string>S</string><key>CFBundleIdentifier</key><string>com.ks.sample</string><key>CFBundleShortVersionString</key><string>%s</string></dict></plist>' "$2" > "$1/Contents/Info.plist"
codesign --force --sign - "$1"
`);
  const commit = (message: string) => { git("-C", repo, "add", "-A"); git("-C", repo, "-c", "user.name=t", "-c", "user.email=t", "commit", "-qm", message); git("-C", repo, "tag", "-f", "built"); };
  git("init", "-q", repo);
  commit("one");
  const shim = (name: string, text: string) => { writeFileSync(join(bin, name), `#!/bin/bash\n${text}\n`); chmodSync(join(bin, name), 0o755); };
  shim("pmset", 'echo "Now drawing from \'AC Power\'"');
  shim("rustc", "echo rustc 1.99");
  shim("cargo", `[ "$1" = clean ] && exit 0
if [ "$1" = fetch ]; then mkdir -p "$CARGO_HOME/registry/cache/i"; printf dep-bytes > "$CARGO_HOME/registry/cache/i/dep-1.0.0.crate"; exit 0; fi
case "$PWD" in ${pc}*|/private${pc}*) who=windows;; *) who=mac;; esac
case "$*" in *"-p extra") who=extra;; esac
echo "$who start" >> "${bin}/order"; sleep 1; echo "$who end" >> "${bin}/order"
[ ! -f fail-$who ] || { echo "$who: the compiler stopped"; exit 1; }
mkdir -p "$CARGO_TARGET_DIR/release"; if [ $who = extra ]; then echo x > "$CARGO_TARGET_DIR/release/extra"; else echo "$who" > "$CARGO_TARGET_DIR/release/program"; fi`);
  // The PC: its drive C: is a folder here.
  shim("cygpath", `echo "\${2/C:/${pc}}"`);
  shim("tar", `/usr/bin/tar "$@" && { [ "$1 $2" != "-xf bundle.tar" ] || sed -i '' "s#C:/#${pc}/#g" job.json; }`);
  shim("ssh", `cmd="\${2//C:\\//${pc}/}"
case "$cmd" in
  *Get-Content*) cat "$(grep -oE "'[^']+'" <<< "$cmd" | tr -d "'")" 2>/dev/null;;
  *New-Item*) grep -oE "'[^']+'" <<< "$cmd" | tr -d "'" | while read -r d; do mkdir -p "$d"; done;;
  "node "*) d="\${cmd##* }"; [ ! -e "$d/src/target/release" ] || exit 1; sed 's#/^C:#/#' | "${process.execPath}" --input-type=module - "$d" && echo "removed" >> "${bin}/order";;
  *Remove-Item*) f=$(grep -oE "'[^']+'" <<< "$cmd" | tr -d "'"); rm -f "$f";;
  *bash.exe*) HOME="${pc}" bash "$(sed -E 's/.*-l "([^"]+)".*/\\1/' <<< "$cmd")";;
  *) exit 0;;
esac`);
  shim("scp", `from="\${1/#pc:C:/${pc}}"; to="\${2/#pc:C:/${pc}}"; case "$from" in *"/*") cp "\${from%?}"* "$to";; *) cp "$from" "$to";; esac`);
  const go = () => {
    writeFileSync(join(bin, "order"), "");
    const work = join(temp(), "work");
    const r = spawnSync(process.execPath, [tool, "build", "--version", "1.3.0", "--variant", "dev", "--repo-dir", repo, "--work", work, "--win-host", "pc", "--cargo-home", cargoHome], { encoding: "utf8", env: { ...process.env, PATH: `${bin}:${process.env.PATH}` } });
    return { ...r, work, all: r.stdout + r.stderr, order: readFileSync(join(bin, "order"), "utf8").trim().split("\n") };
  };
  const good = go();
  assert.equal(good.status, 0, good.all);
  assert.deepEqual(good.order.slice(0, 3).sort(), ["extra start", "mac start", "windows start"], "side by side");
  assert.match(good.stdout, /not known to be on the PC: uploaded/);
  const [dist] = readdirSync(join(good.work, "dev")).filter((f) => f.startsWith("dist-")), meta = dist.replace("dist-", "meta-");
  assert.deepEqual(readdirSync(join(good.work, "dev", dist)).map((f) => `${f}: ${readFileSync(join(good.work, "dev", dist, f), "utf8").trim()}`), ["sample-dev-1.3.0-macos-arm64.dmg: mac", "sample-dev-1.3.0-windows-x64.msi: windows"]);
  assert.deepEqual(readdirSync(join(good.work, "dev", meta)).sort(), ["SHA256SUMS", "build-meta.json", "files-sha256"]);
  assert.match(good.stdout, /^KS_DEV_DMG=.*sample-dev-1\.3\.0-macos-arm64\.dmg$/m);
  assert.deepEqual([readdirSync(join(pc, "ks-release-build")), readdirSync(join(pc, "ks-release-target-cache", "sample")).length], [[], 1], "the PC keeps the third-party code only");
  const metrics = (out: string) => JSON.parse(/^release-build metrics: (.*)$/m.exec(out)![1]).platforms;
  assert.equal(metrics(good.stdout).windows.targetCache.hit, false);

  writeFileSync(join(repo, "fail-windows"), "x");
  commit("two");
  const bad = go();
  assert.equal(bad.status, 1);
  assert.match(bad.stderr, /^ERROR: windows stopped at compile-1: /m);
  assert.match(bad.all, /windows: the compiler stopped/, "the end of the PC's log is shown");
  assert.match(bad.stdout, /already on the PC: not uploaded again/, "the same Cargo.lock");
  assert.ok(bad.order.includes("extra end") && bad.order.includes("mac end") && bad.order.includes("removed"), "the Mac finished, and the PC is clean");
  assert.deepEqual([metrics(bad.stdout).windows.stop, metrics(bad.stdout).windows.targetCache.hit, metrics(bad.stdout).mac.stop], ["compile-1", true, null]);
});

test("submodules are exported at the pinned commit when enabled, and ignored when not", () => {
  const git = (...args: string[]) => {
    const r = spawnSync("git", args, { encoding: "utf8" });
    assert.equal(r.status, 0, r.stderr);
    return r.stdout.trim();
  };
  const subRepo = temp(), mainRepo = temp();
  write(join(subRepo, "rust", "ks-sync", "Cargo.lock"), LOCK);
  git("init", "-q", subRepo);
  git("-C", subRepo, "add", "-A");
  git("-C", subRepo, "-c", "user.name=t", "-c", "user.email=t", "commit", "-qm", "sub-one");
  const pinnedSha = git("-C", subRepo, "rev-parse", "HEAD");
  write(join(subRepo, "rust", "ks-sync", "Cargo.lock"), `${LOCK}\n# newer\n`);
  git("-C", subRepo, "add", "-A");
  git("-C", subRepo, "-c", "user.name=t", "-c", "user.email=t", "commit", "-qm", "sub-two");
  const newerSha = git("-C", subRepo, "rev-parse", "HEAD");

  write(join(mainRepo, "app.txt"), "main");
  git("init", "-q", mainRepo);
  git("-C", mainRepo, "-c", "protocol.file.allow=always", "submodule", "add", "-q", subRepo, "ks-utility");
  git("-C", join(mainRepo, "ks-utility"), "checkout", "-q", pinnedSha);
  git("-C", mainRepo, "add", "-A");
  git("-C", mainRepo, "-c", "user.name=t", "-c", "user.email=t", "commit", "-qm", "main-one");
  // Leave the submodule working tree dirty and on a newer commit: export must still use pinnedSha.
  git("-C", join(mainRepo, "ks-utility"), "checkout", "-q", newerSha);
  write(join(mainRepo, "ks-utility", "dirty.txt"), "should not appear");
  const mainSha = git("-C", mainRepo, "rev-parse", "HEAD");

  const withoutSub = join(temp(), "src");
  extractCleanArchive(mainRepo, mainSha, withoutSub);
  assert.equal(existsSync(join(withoutSub, "app.txt")), true);
  assert.equal(existsSync(join(withoutSub, "ks-utility", "rust", "ks-sync", "Cargo.lock")), false);

  const withSub = join(temp(), "src");
  extractCleanArchive(mainRepo, mainSha, withSub, undefined, { submodules: true });
  assert.equal(readFileSync(join(withSub, "ks-utility", "rust", "ks-sync", "Cargo.lock"), "utf8").replaceAll("\r\n", "\n"), LOCK, "exact pinned commit exported");
  assert.equal(existsSync(join(withSub, "ks-utility", "dirty.txt")), false, "working tree changes never leak");

  // Uninitialized submodule fails loudly.
  const emptyMain = join(temp(), "clone");
  git("clone", "-q", mainRepo, emptyMain);
  assert.throws(() => extractCleanArchive(emptyMain, mainSha, join(temp(), "src"), undefined, { submodules: true }), /submodule ks-utility is not checked out/);
});

test("Gradle isolated home refuses ~/.gradle and passes GRADLE_USER_HOME on Mac and Windows", async () => {
  assert.throws(() => assertDedicatedReleaseGradleHome(join(homedir(), ".gradle")), /development Gradle folder/);
  assert.throws(() => assertDedicatedReleaseGradleHome("C:\\Users\\x\\.gradle\\"), /development Gradle folder/);
  const gradleHome = join(temp(), "release-gradle-home");
  const w = workFolder("prod", { config: gradleApp, gradleHome }, gradleApp);
  mkdirSync(dirname(join(w.root, "src", gradleApp.cargo.lock)), { recursive: true });
  write(join(w.root, "src", gradleApp.cargo.lock), LOCK);
  const seen: { argv: string[]; gradleHome?: string }[] = [];
  const run = (_: string, argv: string[], options: any) => {
    seen.push({ argv, gradleHome: options.env.GRADLE_USER_HOME });
    if (argv[0] === "sh") write(argv.at(-1)!, "msi");
  };
  await buildHere(w.root, w.job, { run, start: async (...a: any[]) => run(a[0], a[1], a[2]), exec: () => "rustc 1.99" });
  assert.ok(seen.length >= 2);
  assert.ok(seen.every((s) => s.gradleHome === gradleHome.replaceAll("\\", "/")));
  assert.equal(existsSync(gradleHome), true);
  assert.ok(!seen.some((s) => s.argv[0] === "cargo" && s.argv[1] === "clean"), "cargo.cleanOwn: false skips cargo clean");

  // Windows remote runner passes gradleHome in job.json and creates the folder.
  const winRoot = temp(), log: string[] = [];
  let sentJob: any = null;
  write(join(winRoot, "stage", "src", gradleApp.cargo.lock), LOCK);
  const exec = (cmd: string, args: string[]) => {
    log.push([cmd, ...args].join(" "));
    if (cmd === "tar") sentJob = JSON.parse(readFileSync(join(winRoot, "stage", "job.json"), "utf8"));
    if (cmd === "scp" && /sums\.txt$/.test(args[1])) writeFileSync(args[1], `${hex("msi")}  a.msi\n`);
    if (cmd === "scp" && /\/out\/\*$/.test(args[0])) writeFileSync(join(args[1], "a.msi"), "msi");
    return "";
  };
  buildOnWindows(winRoot, { config: gradleApp, variant: "prod", version: "1.9.0", commit: "b".repeat(40), host: "pc", winCargoHome: "C:/home/a", winGradleHome: "C:/gradle/a", winTargetCacheRoot: "C:/cache/a", warm: false }, exec);
  assert.ok(log.some((l) => l.includes("'C:/gradle/a'")), "remote creates isolated Gradle home");
  assert.equal(sentJob?.gradleHome, "C:/gradle/a");
});

test("cargo.cleanOwn: false skips cargo clean even when target/release exists", async () => {
  const cache = temp(), log: string[] = [];
  const w = workFolder("prod", { config: gradleApp, targetCacheRoot: cache }, gradleApp);
  write(join(w.root, "src", gradleApp.cargo.lock), LOCK);
  const key = targetCacheName(gradleApp, join(w.root, "src"), "windows", "prod", "rustc 1.99");
  write(join(cache, key, "release", "kept.txt"), "keep");
  const run = (_: string, argv: string[]) => {
    log.push(argv.join(" "));
    if (argv[0] === "sh") write(argv.at(-1)!, "msi");
  };
  await buildHere(w.root, w.job, { run, start: async (...a: any[]) => run(a[0], a[1]), exec: () => "rustc 1.99" });
  assert.ok(!log.some((l) => l.startsWith("cargo clean")), "cargo clean was skipped");
  assert.equal(readFileSync(join(cache, key, "release", "kept.txt"), "utf8"), "keep");
});

test("mac.firstSigned allows only the exact ad-hoc previousVersion -> version transition", posix, async () => {
  const adhocKeys = (installedVersion: string, { adhoc = true, hasCert = false } = {}) => (cmd: string, args: string[]) => {
    if (cmd === "security" && args[0] === "list-keychains" && !args.includes("-s")) return '    "/Users/a/login.keychain-db"\n';
    if (cmd === "security" && args[0] === "find-identity") return `  1) ${SHA1.toUpperCase()} "Suite signing"\n`;
    if (cmd === "security" && args[0] === "find-certificate") return "-----BEGIN CERTIFICATE-----\nMIIB\n-----END CERTIFICATE-----\n";
    if (cmd === "codesign" && args[1]?.startsWith("--extract-certificates=")) {
      if (hasCert) writeFileSync(`${args[1].split("=")[1]}0`, "der");
      return "";
    }
    if (cmd === "codesign" && args[0] === "-dv") return adhoc ? "Signature=adhoc\n" : "Authority=Other\n";
    if (cmd === "openssl") return `x Fingerprint=${colons(args.includes("-sha1") ? SHA1 : args.includes("DER") ? "cd".repeat(32) : SHA256)}\n`.replace("x ", args.includes("-sha1") ? "SHA1 " : "SHA256 ");
    if (cmd.endsWith("PlistBuddy")) return `${installedVersion}\n`;
    return "";
  };
  const fs = gradleApp.mac.firstSigned;
  const check = (version: string, installedVersion: string, opts?: { adhoc?: boolean; hasCert?: boolean; firstSigned?: any }) =>
    verifyInstalledAppCert({ keychainCertSha256: SHA256, keychainSha1: SHA1, refApp: "/Applications/Sample Beam.app", version, firstSigned: opts && "firstSigned" in opts ? opts.firstSigned : fs, exec: adhocKeys(installedVersion, opts) });

  assert.equal(check("1.9.0", "1.8.1").ok, true, "exact 1.8.1 ad-hoc -> 1.9.0 allowed");
  assert.equal(check("1.9.0", "1.8.1", { firstSigned: null }).ok, false, "refused without firstSigned");
  assert.match(check("1.9.1", "1.8.1").problem, /only allows version 1\.9\.0/, "refused for later version");
  assert.match(check("1.9.0", "1.8.0").problem, /from 1\.8\.1 to 1\.9\.0/, "refused for wrong installed version");
  assert.match(check("1.9.0", "1.8.1", { adhoc: false }).problem, /not ad hoc signed/, "refused when not ad hoc");
  assert.match(check("1.9.0", "1.8.1", { hasCert: true }).problem, /mismatch/, "never bypasses a real certificate");

  // Full Mac buildHere resolves repo-relative mac.bundle path inside src and signs only while keychain is open.
  const w = workFolder("prod", { platform: "mac", version: "1.9.0", config: gradleApp, keychain: "k", refApp: "/Applications/Sample Beam.app" }, gradleApp);
  write(join(w.root, "src", gradleApp.cargo.lock), LOCK);
  const absBundle = join(w.root, "src", gradleApp.mac.bundle.prod);
  const log: string[] = [];
  let open = false;
  const sign = (_: string, fn: (path: string) => unknown) => { open = true; try { return fn("/k"); } finally { open = false; } };
  const baseExec = adhocKeys("1.8.1");
  await buildHere(w.root, w.job, {
    sign,
    exec: (cmd: string, args: string[]) => (cmd.endsWith("PlistBuddy") && args[2]?.startsWith(absBundle) ? "1.9.0\n" : baseExec(cmd, args)),
    run: (_: string, argv: string[]) => {
      log.push(`${open ? "open" : "closed"} ${argv.join(" ")}`);
      if (argv[0] === "./gradlew") mkdirSync(join(absBundle, "Contents"), { recursive: true });
      if (argv[1] === "scripts/mac/make-dmg.sh") write(argv.at(-1)!, "dmg");
    },
  });
  assert.ok(log.some((l) => l.startsWith("open sh scripts/mac/sign-app.sh " + absBundle)), "repo-relative mac.bundle resolved to src/");
  assert.ok(log.some((l) => l.startsWith("closed ./gradlew ")));
  assert.ok(log.some((l) => l.startsWith("closed sh scripts/mac/make-dmg.sh ")));
});

test("multi-app release-build.json: validation, uniqueness, desktop-apps output, and plan", () => {
  assert.equal(isMultiApp(multiApp), true);
  assert.equal(isMultiApp(cargoApp), false);
  assert.equal(appsOf(multiApp).length, 2);
  assert.equal(appsOf(cargoApp).length, 1);
  assert.deepEqual(configProblems(multiApp), []);
  assert.equal(desktopAppsForVerify(cargoApp), null);
  const verifyApps = desktopAppsForVerify(multiApp);
  assert.equal(verifyApps.length, 2);
  assert.equal(verifyApps[0]["file-infix"], "server");
  assert.equal(verifyApps[0].former, true);
  assert.equal(verifyApps[0]["renamed-from"], "KS SampleHub Server");
  assert.equal(verifyApps[0].mac, true);
  assert.equal(verifyApps[0].windows, true);
  assert.equal(verifyApps[1]["file-infix"], "");
  assert.equal(verifyApps[1]["bundle-id"], "com.ks.samplehub.client");

  assert.deepEqual(expectedPrimaryFiles(multiApp, "v1.14.0"), [
    "sample-hub-v1.14.0-server-macos-arm64.dmg",
    "sample-hub-v1.14.0-server-windows-x64.msi",
    "sample-hub-v1.14.0-macos-arm64.dmg",
    "sample-hub-v1.14.0-windows-x64.msi",
  ]);
  assert.deepEqual(expectedPrimaryFiles(multiApp, "windows-v1.14.0"), [
    "sample-hub-v1.14.0-server-windows-x64.msi",
    "sample-hub-v1.14.0-windows-x64.msi",
  ]);
  assert.deepEqual(expectedPrimaryFiles(multiApp, "mac-v1.14.0", "all", "dev"), [
    "sample-hub-dev-1.14.0-server-macos-arm64.dmg",
    "sample-hub-dev-1.14.0-macos-arm64.dmg",
  ]);

  const bad = (change: (c: any) => void) => { const c = structuredClone(multiApp); change(c); return configProblems(c).join("; "); };
  assert.match(bad((c) => { c.apps = [c.apps[0]]; }), /two or more apps/);
  assert.match(bad((c) => { c.files = cargoApp.files; }), /files: cannot be combined with apps/);
  assert.match(bad((c) => { c.mac = cargoApp.mac; }), /mac: cannot be combined with apps/);
  assert.match(bad((c) => { c.steps = cargoApp.steps; }), /steps: cannot be combined with apps/);
  assert.match(bad((c) => { c.apps[1].app = c.apps[0].app; }), /duplicate app/);
  assert.match(bad((c) => { c.apps[1].name = c.apps[0].name; }), /duplicate name/);
  assert.match(bad((c) => { c.apps[1].fileInfix = c.apps[0].fileInfix; }), /duplicate fileInfix/);
  assert.match(bad((c) => { c.apps[1].bundleId = c.apps[0].bundleId; }), /duplicate bundleId/);
  assert.match(bad((c) => { c.apps[1].files.windows.prod = c.apps[0].files.windows.prod; }), /duplicate file/);
  assert.match(bad((c) => { c.apps[1].mac.installed = c.apps[0].mac.installed; }), /duplicate mac\.installed/);
  assert.match(bad((c) => { c.apps[1].former = true; }), /only one app can be "former"/);
  assert.match(bad((c) => { c.apps[1].renamedFrom = "Old"; }), /belongs to the former app/);
  assert.match(bad((c) => { delete c.apps[1].bundleId; }), /required for macOS/);

  const cli = (...args: string[]) => spawnSync(process.execPath, [tool, ...args], { encoding: "utf8" });
  const deskSingle = cli("desktop-apps", "--config", at("own-build/cargo-app.json"));
  assert.equal(deskSingle.status, 0, deskSingle.stderr);
  assert.equal(deskSingle.stdout.trim(), "");
  const deskMulti = cli("desktop-apps", "--config", at("own-build/multi-app.json"));
  assert.equal(deskMulti.status, 0, deskMulti.stderr);
  assert.deepEqual(JSON.parse(deskMulti.stdout), verifyApps);

  const plan = cli("plan", "--version", "1.14.0", "--config", at("own-build/multi-app.json"));
  assert.equal(plan.status, 0, plan.stderr);
  assert.match(plan.stdout, /\[sample-hub-server\] Sample Hub Server \(server\)/);
  assert.match(plan.stdout, /\[sample-hub-client\] Sample Hub Client/);
  assert.match(plan.stdout, /sample-hub-v1\.14\.0-server-windows-x64\.msi/);
  assert.match(plan.stdout, /sample-hub-v1\.14\.0-windows-x64\.msi/);
});

test("multi-app buildHere produces both apps + one sums.txt, upload-draft puts all in one draft, and rehearse checks both apps", posix, async () => {
  // 1. Windows buildHere creates both MSIs and one sums.txt with both entries.
  const w = workFolder("prod", { config: multiApp, platform: "windows", version: "1.14.0" }, multiApp);
  write(join(w.root, "src", multiApp.cargo.lock), LOCK);
  const seenVerify: string[][] = [];
  const run = (_: string, argv: string[]) => {
    if (argv[0] === "sh") write(argv.at(-1)!, `msi:${basename(argv.at(-1)!)}`);
  };
  const exec = (cmd: string, args: string[]) => {
    if (cmd === "rustc") return "rustc 1.99";
    if (cmd === process.execPath) seenVerify.push(args);
    return "";
  };
  const res = await buildHere(w.root, w.job, { run, start: async (...a: any[]) => run(a[0], a[1]), exec });
  assert.deepEqual(readdirSync(join(w.root, "out")).sort(), [
    "sample-hub-v1.14.0-server-windows-x64.msi",
    "sample-hub-v1.14.0-windows-x64.msi",
  ]);
  const sums = readFileSync(join(w.root, "sums.txt"), "utf8");
  assert.equal(sums.trim().split("\n").length, 2);
  assert.equal(Object.keys(res.sizes).length, 2);
  assert.equal(seenVerify.length, 2);
  for (const args of seenVerify) assert.ok(args.includes("--apps"), "identity check receives --apps");

  // 2. Mac buildHere signs both apps inside ONE keychain unlock.
  const m = workFolder("prod", { config: multiApp, platform: "mac", version: "1.14.0", keychain: "k" }, multiApp);
  write(join(m.root, "src", multiApp.cargo.lock), LOCK);
  let unlocks = 0;
  const macSignLog: string[] = [];
  const sign = (_: string, fn: (path: string) => unknown) => { unlocks++; return fn("/k"); };
  const baseExec = keys([]);
  await buildHere(m.root, m.job, {
    sign,
    exec: (cmd: string, args: string[]) => {
      if (cmd.endsWith("PlistBuddy")) return "1.14.0\n";
      return baseExec(cmd, args);
    },
    run: (_: string, argv: string[]) => {
      if (argv[0] === "./gradlew") {
        for (const a of multiApp.apps) mkdirSync(join(m.root, "src", a.mac.bundle.prod, "Contents"), { recursive: true });
      }
      if (argv[1] === "scripts/mac/sign-app.sh") macSignLog.push(basename(argv[2]));
      if (argv[1] === "scripts/mac/make-dmg.sh") write(argv.at(-1)!, `dmg:${basename(argv.at(-1)!)}`);
    },
  });
  assert.equal(unlocks, 1, "both Mac apps share one keychain unlock");
  assert.deepEqual(macSignLog, ["Sample Hub Server.app", "Sample Hub Client.app"]);
  assert.deepEqual(readdirSync(join(m.root, "out")).sort(), [
    "sample-hub-v1.14.0-macos-arm64.dmg",
    "sample-hub-v1.14.0-server-macos-arm64.dmg",
  ]);

  // 3. upload-draft creates ONE single draft holding all 4 installers + SHA256SUMS + files-sha256.
  const filesDir = temp(), metaDir = temp();
  for (const name of expectedPrimaryFiles(multiApp, "v1.14.0")) write(join(filesDir, name), name);
  writeChecksums(filesDir, metaDir);
  const ghCalls: string[] = [];
  const fakeGh = (cmd: string, args: string[]) => {
    assert.equal(cmd, "gh");
    ghCalls.push(args.join(" "));
    if (args[0] === "api" && args[1] === "--paginate") return JSON.stringify([[]]);
    return "";
  };
  const uploaded = uploadDraftRelease({ repo: "o/sample-hub", tag: "v1.14.0", title: "Sample Hub 1.14.0", notesFile: "notes.md", filesDir, metaDir, exec: fakeGh });
  assert.equal(uploaded.assetCount, 6);
  const createCalls = ghCalls.filter((c) => c.startsWith("release create "));
  assert.equal(createCalls.length, 1, "one draft release only");
  for (const name of expectedPrimaryFiles(multiApp, "v1.14.0")) assert.ok(createCalls[0].includes(name), name);

  // 4. rehearse checks BOTH apps with --apps passed to release-verify.mjs.
  const verifyAppsCalls: string[] = [];
  const bin = temp();
  const prevRelease = {
    tag_name: "v1.13.0", draft: false, prerelease: false,
    assets: expectedPrimaryFiles(multiApp, "v1.13.0").map((name: string) => ({ name, size: 3, digest: `sha256:${hex("old")}`, download_count: 1, browser_download_url: `https://github.com/o/sample-hub/releases/download/v1.13.0/${name}` })),
  };
  writeFileSync(join(bin, "releases.json"), JSON.stringify([prevRelease]));
  writeFileSync(join(bin, "gh"), `#!/bin/sh
case "$*" in
  "release download"*) while [ $# -gt 0 ]; do case "$1" in --dir|-D) dir=$2;; --pattern|-p) name=$2;; esac; shift; done; mkdir -p "$dir"; printf old > "$dir/$name";;
  *) cat "${bin}/releases.json";;
esac
`);
  chmodSync(join(bin, "gh"), 0o755);
  const problems = rehearse(
    { config: multiApp, repoDir: temp(), version: "1.14.0", platforms: ["mac", "windows"], repo: "o/sample-hub", signing: false },
    {
      exec: (cmd: string, args: string[], options: any) => {
        if (cmd === process.execPath && args.includes("--apps")) verifyAppsCalls.push(args[1]);
        const r = spawnSync(cmd, args, { encoding: "utf8", env: { ...(options?.env ?? process.env), PATH: `${bin}:${process.env.PATH}` } });
        if (r.status !== 0) throw new Error((r.stdout + r.stderr).trim() || `${cmd} failed`);
        return r.stdout;
      },
    },
  );
  assert.deepEqual(problems, []);
  for (const step of ["previous", "updater", "published", "baseline"]) assert.ok(verifyAppsCalls.includes(step), `missing --apps on ${step}`);
});

test("R2: Gradle app on Mac fails preflight with one-line error for missing/bad ANDROID_HOME or JAVA_HOME", () => {
  assert.equal(isGradleApp(gradleApp), true);
  assert.equal(isGradleApp(multiApp), true);
  assert.equal(isGradleApp(cargoApp), false);

  const home = "/Users/tester";
  const goodAndroid = `${home}/Library/Android/sdk`;
  const goodJava = `${home}/ks-build-tools/temurin-17.jdk/Contents/Home`;
  const validPaths = new Set([goodAndroid, `${goodAndroid}/platforms`, `${goodAndroid}/platform-tools`, `${goodJava}/bin/java`, "/opt/homebrew/opt/openjdk@17/bin/java", "/Users/tester/ks-build-tools/temurin-25.jdk/Contents/Home/bin/java"]);
  const exists = (p: string) => validPaths.has(p);
  const javaVer = (bin: string) => (bin.includes("temurin-25") ? 'openjdk version "25.0.1" 2026-10-20\n' : 'openjdk version "17.0.13" 2026-10-15\n');

  // Good environment passes cleanly.
  assert.deepEqual(
    checkMacGradleToolchain({ env: { ANDROID_HOME: goodAndroid, JAVA_HOME: goodJava }, isMac: true, home, exists, exec: javaVer }),
    [],
  );
  // Non-Mac skips Mac Gradle toolchain check.
  assert.deepEqual(
    checkMacGradleToolchain({ env: {}, isMac: false, home, exists, exec: javaVer }),
    [],
  );
  // Missing ANDROID_HOME.
  const noAndroid = checkMacGradleToolchain({ env: { JAVA_HOME: goodJava }, isMac: true, home, exists, exec: javaVer });
  assert.equal(noAndroid.length, 1);
  assert.match(noAndroid[0], /ANDROID_HOME.*Library\/Android\/sdk/);
  // Invalid ANDROID_HOME directory.
  const badAndroid = checkMacGradleToolchain({ env: { ANDROID_HOME: "/missing/sdk", JAVA_HOME: goodJava }, isMac: true, home, exists, exec: javaVer });
  assert.equal(badAndroid.length, 1);
  assert.match(badAndroid[0], /ANDROID_HOME.*\/missing\/sdk.*Library\/Android\/sdk/);
  // Missing JAVA_HOME.
  const noJava = checkMacGradleToolchain({ env: { ANDROID_HOME: goodAndroid }, isMac: true, home, exists, exec: javaVer });
  assert.equal(noJava.length, 1);
  assert.match(noJava[0], /JAVA_HOME.*temurin-17\.jdk\/Contents\/Home/);
  // Homebrew Java rejected even if Java 17.
  const brewJava = checkMacGradleToolchain({ env: { ANDROID_HOME: goodAndroid, JAVA_HOME: "/opt/homebrew/opt/openjdk@17" }, isMac: true, home, exists, exec: javaVer });
  assert.equal(brewJava.length, 1);
  assert.match(brewJava[0], /Homebrew.*temurin-17\.jdk\/Contents\/Home/);
  // Wrong Java major version (25 instead of 17).
  const java25 = checkMacGradleToolchain({ env: { ANDROID_HOME: goodAndroid, JAVA_HOME: `${home}/ks-build-tools/temurin-25.jdk/Contents/Home` }, isMac: true, home, exists, exec: javaVer });
  assert.equal(java25.length, 1);
  assert.match(java25[0], /Java 25.*Java 17.*temurin-17\.jdk\/Contents\/Home/);
  // Wired into runPreflight only for Gradle apps targeting mac.
  const base = { repoDir: ".", commit: "a".repeat(40), isDirty: false, isPushed: true, powerStatus: { onAc: true, batteryPercent: 100 }, freeDiskBytes: MIN_FREE_DISK_BYTES, isMac: true, home, exists, exec: javaVer };
  assert.equal(runPreflight({ ...base, config: gradleApp, platforms: ["mac"], env: {} }).problems.length, 2);
  assert.equal(runPreflight({ ...base, config: gradleApp, platforms: ["windows"], env: {} }).ok, true);
  assert.equal(runPreflight({ ...base, config: cargoApp, platforms: ["mac"], env: {} }).ok, true);
  assert.equal(runPreflight({ ...base, config: gradleApp, platforms: ["mac"], env: { ANDROID_HOME: goodAndroid, JAVA_HOME: goodJava } }).ok, true);
});
