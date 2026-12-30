// Isolated release-only FFmpeg cache (typescript/tools/ffmpeg-cache.mjs, R3 in neon-specs/65).
import { test } from "node:test";
import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import { existsSync, mkdirSync, mkdtempSync, readFileSync, readdirSync, rmSync, symlinkSync, utimesSync, writeFileSync } from "node:fs";
import { homedir, tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";
// @ts-ignore: a plain JavaScript module
import { FFMPEG_CACHE_MANIFEST, assertDedicatedReleaseFfmpegCacheRoot, computeFfmpegCacheKey, populateFfmpegCacheDir, prepareReleaseFfmpegCache, pruneFfmpegCacheDirs, verifyFfmpegCacheDir, writeFfmpegCacheManifest } from "../tools/ffmpeg-cache.mjs";
// @ts-ignore: a plain JavaScript module
import { buildEnv, buildHere, loadConfig } from "../tools/release-build.mjs";

const at = (path: string) => fileURLToPath(new URL(path, import.meta.url));
const temp = () => mkdtempSync(join(tmpdir(), "ks-ffmpeg-cache-"));
const write = (path: string, text: string) => { mkdirSync(dirname(path), { recursive: true }); writeFileSync(path, text); };

const SHA = "1a4d394ae63d190a526cd052eb4415c156b5c5e2df37efab41a7de0b8fde2433";
const BASE_INPUTS = {
  version: "9.1",
  sourceSha256: SHA,
  flags: ["--enable-shared", "--disable-static", "--enable-nvenc"],
  compilerVersion: "gcc.exe (Rev9, Built by MSYS2 project) 16.2.0",
  platform: "windows",
  variant: "prod",
};

test("R3: cache key is v1-prod-<16hex>, changes with version/sha/flags/compiler, and refuses dev", () => {
  const key = (more = {}) => computeFfmpegCacheKey({ ...BASE_INPUTS, ...more });
  assert.match(key(), /^v1-prod-[0-9a-f]{16}$/);
  assert.equal(key({ flags: [...BASE_INPUTS.flags].join(" ") }), key(), "array and string flags match");

  const varied = [
    { version: "9.2" },
    { sourceSha256: "b".repeat(64) },
    { flags: ["--enable-shared", "--disable-static"] },
    { compilerVersion: "gcc.exe (Rev10, Built by MSYS2 project) 16.3.0" },
    { platform: "macos-arm64" },
  ].map(key);
  assert.equal(new Set([key(), ...varied]).size, 6, "every input produces a distinct cache key");

  assert.throws(() => computeFfmpegCacheKey({ ...BASE_INPUTS, variant: "dev" }), /prod/);
  assert.throws(() => computeFfmpegCacheKey({ ...BASE_INPUTS, sourceSha256: "short" }), /sha256/i);
  assert.throws(() => computeFfmpegCacheKey({ ...BASE_INPUTS, compilerVersion: "   " }), /compiler/);
});

test("R3: refuses shared development cache roots and keeps STREAMFLIX_FFMPEG_CACHE empty", () => {
  assert.equal(buildEnv("/t", "/c").STREAMFLIX_FFMPEG_CACHE, "");
  assert.throws(() => assertDedicatedReleaseFfmpegCacheRoot("", {}), /required/);
  assert.throws(() => assertDedicatedReleaseFfmpegCacheRoot("C:/ks-cache/ffmpeg", {}), /shared|development/i);
  assert.throws(() => assertDedicatedReleaseFfmpegCacheRoot(join(homedir(), ".gradle", "ffmpeg"), {}), /shared|development/i);
  assert.throws(
    () => assertDedicatedReleaseFfmpegCacheRoot("D:/dev-ffmpeg", { STREAMFLIX_FFMPEG_CACHE: "D:/dev-ffmpeg" }),
    /STREAMFLIX_FFMPEG_CACHE/,
  );
  const okRoot = join(temp(), "ks-release-ffmpeg-cache");
  assert.equal(assertDedicatedReleaseFfmpegCacheRoot(okRoot, { STREAMFLIX_FFMPEG_CACHE: "D:/other" }), okRoot);
});

test("R3: manifest is written last, verifies cleanly, and rejects missing/tampered/extra files", () => {
  const src = temp();
  const root = temp();
  write(join(src, "ffmpeg.exe"), "bin-ffmpeg");
  write(join(src, "ffprobe.exe"), "bin-ffprobe");
  write(join(src, "avcodec-63.dll"), "dll-bytes");
  write(join(src, "SOURCE.txt"), "FFmpeg 9.1");

  const key = computeFfmpegCacheKey(BASE_INPUTS);
  const entry = join(root, key);
  const res = populateFfmpegCacheDir(src, entry);
  assert.equal(res.fileCount, 4);
  assert.ok(existsSync(join(entry, FFMPEG_CACHE_MANIFEST)));
  assert.ok(!existsSync(`${entry}.partial`), "no partial dir left behind");
  assert.deepEqual(verifyFfmpegCacheDir(entry), { ok: true, fileCount: 4 });

  // Tampered byte -> fail
  const tampered = join(root, "tampered");
  populateFfmpegCacheDir(src, tampered);
  writeFileSync(join(tampered, "ffmpeg.exe"), "corrupted");
  assert.equal(verifyFfmpegCacheDir(tampered).ok, false);

  // Extra unexpected file -> fail
  const extra = join(root, "extra");
  populateFfmpegCacheDir(src, extra);
  writeFileSync(join(extra, "injected.dll"), "nope");
  assert.equal(verifyFfmpegCacheDir(extra).ok, false);

  // Missing file -> fail
  const missing = join(root, "missing");
  populateFfmpegCacheDir(src, missing);
  rmSync(join(missing, "avcodec-63.dll"));
  assert.equal(verifyFfmpegCacheDir(missing).ok, false);

  // Missing manifest (interrupted write before manifest renamed last) -> fail
  const incomplete = join(root, "incomplete");
  populateFfmpegCacheDir(src, incomplete);
  rmSync(join(incomplete, FFMPEG_CACHE_MANIFEST));
  assert.equal(verifyFfmpegCacheDir(incomplete).ok, false);

  // Re-writing manifest after restoring makes it valid again
  writeFfmpegCacheManifest(incomplete);
  assert.deepEqual(verifyFfmpegCacheDir(incomplete), { ok: true, fileCount: 4 });

  // prepareReleaseFfmpegCache purges corrupt entries so rebuild starts clean
  writeFileSync(join(entry, "ffmpeg.exe"), "bad");
  const miss = prepareReleaseFfmpegCache({ cacheRoot: root, inputs: BASE_INPUTS });
  assert.equal(miss.hit, false);
  assert.match(miss.reason, /checksum mismatch/);
  assert.ok(!existsSync(entry), "corrupt cache dir removed");

  // Re-populate and verify hit
  populateFfmpegCacheDir(src, entry);
  const hit = prepareReleaseFfmpegCache({ cacheRoot: root, inputs: BASE_INPUTS });
  assert.equal(hit.hit, true);
  assert.equal(hit.key, key);
  assert.equal(hit.fileCount, 4);
});

test("R3: pruneFfmpegCacheDirs keeps newest prod entries and never touches foreign or dev dirs", () => {
  const src = temp();
  const root = temp();
  write(join(src, "ffmpeg.exe"), "ok");
  const names = [1, 2, 3].map((n) => `v1-prod-${`${n}`.repeat(16)}`);
  names.forEach((name, i) => {
    const dir = join(root, name);
    populateFfmpegCacheDir(src, dir);
    const t = new Date(`2026-12-2${i}T00:00:00Z`);
    utimesSync(join(dir, FFMPEG_CACHE_MANIFEST), t, t);
  });
  mkdirSync(join(root, "foreign"));
  mkdirSync(join(root, `v1-dev-${"9".repeat(16)}`));
  const pruned = pruneFfmpegCacheDirs(root, { keep: 2, activeName: names[2] });
  assert.deepEqual(pruned.pruned, [names[0]]);
  assert.equal(readdirSync(root).length, 4);
});

test("R3: buildHere uses isolated cache only for Windows prod and DEV never touches it", async () => {
  const cargoApp = loadConfig(at("own-build/cargo-app.json"));
  const depHex = createHash("sha256").update("dep-bytes").digest("hex");
  const LOCK = `version = 4\n\n[[package]]\nname = "app"\nversion = "1.2.0"\n\n[[package]]\nname = "dep"\nversion = "1.0.0"\nsource = "registry+https://github.com/rust-lang/crates.io-index"\nchecksum = "${depHex}"\n`;
  const cacheRoot = join(temp(), "ks-release-ffmpeg-cache");
  const fakeFfmpeg = temp();
  write(join(fakeFfmpeg, "ffmpeg.exe"), "ffmpeg-prod");
  write(join(fakeFfmpeg, "SOURCE.txt"), "FFmpeg 9.1");

  const runBuild = async (variant: string, withPrepopulated: boolean) => {
    const root = temp();
    const cargoHome = temp();
    const outFfmpeg = join(root, "src", "desktop", "windows", "build", "ffmpeg-resources", "windows", "ffmpeg");
    write(join(root, "src", cargoApp.cargo.lock), LOCK);
    write(join(root, "src", cargoApp.cargo.manifest), "[package]\nname = \"app\"\n");
    write(join(cargoHome, "registry", "cache", "index", "dep-1.0.0.crate"), "dep-bytes");
    if (withPrepopulated) {
      populateFfmpegCacheDir(fakeFfmpeg, join(cacheRoot, computeFfmpegCacheKey(BASE_INPUTS)));
    }
    const seenEnv: Record<string, string | undefined>[] = [];
    const run = (_p: string, argv: string[], opts: any) => {
      seenEnv.push({ STREAMFLIX_FFMPEG_CACHE: opts.env.STREAMFLIX_FFMPEG_CACHE, KS_RELEASE_FFMPEG_CACHE_DIR: opts.env.KS_RELEASE_FFMPEG_CACHE_DIR });
      if (argv[0] === "nice" && argv.includes("voice")) {
        write(join(opts.env.CARGO_TARGET_DIR, "release", "voice.exe"), "voice");
      }
      if (argv[0] === "cargo" && argv[1] === "build") {
        write(join(opts.env.CARGO_TARGET_DIR, "release", "app.exe"), "app");
        write(join(outFfmpeg, "ffmpeg.exe"), "ffmpeg-built");
        write(join(outFfmpeg, "SOURCE.txt"), "FFmpeg 9.1");
      }
      if (/make-msi/.test(argv.join())) write(argv.at(-1)!, "msi");
      if (/pack-archives/.test(argv.join())) write(join(root, "out", "extra-1.3.0.zip"), "zip");
    };
    const job = {
      config: cargoApp,
      platform: "windows",
      variant,
      version: "1.3.0",
      commit: "c".repeat(40),
      repo: "o/app",
      cargoHome,
      warm: false,
      previous: false,
      ffmpegCacheRoot: cacheRoot,
      ffmpegInputs: { ...BASE_INPUTS, variant: "prod" },
      ffmpegOutputDir: outFfmpeg,
    };
    const res = await buildHere(root, job, { run, start: async (...a: any[]) => run(...a), exec: () => "" });
    return { res, seenEnv };
  };

  // DEV build never touches cacheRoot and always empties STREAMFLIX_FFMPEG_CACHE
  const dev = await runBuild("dev", false);
  assert.equal(dev.res.ffmpegCache.enabled, false);
  assert.equal(existsSync(cacheRoot), false, "DEV must never create or write release FFmpeg cache");
  assert.ok(dev.seenEnv.every((e) => e.STREAMFLIX_FFMPEG_CACHE === "" && !e.KS_RELEASE_FFMPEG_CACHE_DIR));

  // Prod miss compiles and populates cache with manifest
  const miss = await runBuild("prod", false);
  assert.deepEqual([miss.res.ffmpegCache.enabled, miss.res.ffmpegCache.hit], [true, false]);
  assert.ok(miss.seenEnv.every((e) => e.STREAMFLIX_FFMPEG_CACHE === ""));
  const entry = join(cacheRoot, miss.res.ffmpegCache.key);
  assert.equal(verifyFfmpegCacheDir(entry).ok, true);

  // Prod hit verifies and exposes verified read-only directory (STREAMFLIX_FFMPEG_CACHE still empty!)
  const hit = await runBuild("prod", true);
  assert.deepEqual([hit.res.ffmpegCache.enabled, hit.res.ffmpegCache.hit], [true, true]);
  assert.ok(hit.seenEnv.every((e) => e.STREAMFLIX_FFMPEG_CACHE === "" && e.KS_RELEASE_FFMPEG_CACHE_DIR === entry));
});

test("R3: refuses symlinks inside cache directory (files, directories, and manifest)", () => {
  const src = temp();
  const root = temp();
  const outside = temp();
  write(join(src, "ffmpeg.exe"), "bin-ffmpeg");
  write(join(outside, "evil.dll"), "evil");

  // Symlink in source dir -> writeFfmpegCacheManifest throws
  const srcWithLink = temp();
  write(join(srcWithLink, "ffmpeg.exe"), "bin-ffmpeg");
  symlinkSync(join(outside, "evil.dll"), join(srcWithLink, "link.dll"));
  assert.throws(() => writeFfmpegCacheManifest(srcWithLink), /not a plain file/);

  // File symlink inside valid cache dir -> verify fails and prepare deletes it
  const key = computeFfmpegCacheKey(BASE_INPUTS);
  const fileLinkDir = join(root, key);
  populateFfmpegCacheDir(src, fileLinkDir);
  symlinkSync(join(outside, "evil.dll"), join(fileLinkDir, "link.dll"));
  const fileCheck = verifyFfmpegCacheDir(fileLinkDir);
  assert.equal(fileCheck.ok, false);
  assert.match(fileCheck.reason, /not a plain file/);
  const miss = prepareReleaseFfmpegCache({ cacheRoot: root, inputs: BASE_INPUTS });
  assert.equal(miss.hit, false);
  assert.match(miss.reason, /not a plain file/);
  assert.ok(!existsSync(fileLinkDir), "symlink-poisoned cache dir removed");

  // Directory symlink inside valid cache dir -> verify fails
  const dirLinkDir = join(root, "dir-link");
  populateFfmpegCacheDir(src, dirLinkDir);
  symlinkSync(outside, join(dirLinkDir, "sub"));
  const dirCheck = verifyFfmpegCacheDir(dirLinkDir);
  assert.equal(dirCheck.ok, false);
  assert.match(dirCheck.reason, /not a plain file/);

  // Symlinked manifest -> verify fails
  const manifestLinkDir = join(root, "manifest-link");
  populateFfmpegCacheDir(src, manifestLinkDir);
  const savedManifest = readFileSync(join(manifestLinkDir, FFMPEG_CACHE_MANIFEST), "utf8");
  const outsideManifest = join(outside, FFMPEG_CACHE_MANIFEST);
  writeFileSync(outsideManifest, savedManifest);
  rmSync(join(manifestLinkDir, FFMPEG_CACHE_MANIFEST));
  symlinkSync(outsideManifest, join(manifestLinkDir, FFMPEG_CACHE_MANIFEST));
  const manifestCheck = verifyFfmpegCacheDir(manifestLinkDir);
  assert.equal(manifestCheck.ok, false);
  assert.match(manifestCheck.reason, /symlink/);

  // Symlinked cache root entry directory -> verify fails
  const rootLink = join(root, "entry-link");
  const realDir = join(root, "real-dir");
  populateFfmpegCacheDir(src, realDir);
  symlinkSync(realDir, rootLink);
  const rootCheck = verifyFfmpegCacheDir(rootLink);
  assert.equal(rootCheck.ok, false);
  assert.match(rootCheck.reason, /symlink/);
});
