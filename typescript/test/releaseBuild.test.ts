import { test } from "node:test";
import assert from "node:assert/strict";
import { mkdirSync, mkdtempSync, readFileSync, rmSync, unlinkSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import {
  MIN_FREE_DISK_BYTES,
  buildPlan,
  checkReferencedWorkflows,
  isolatedBuildEnv,
  runDryRunSelfCheck,
  runPreflight,
  verifyMacCertMatch,
  verifyOwnBuildFiles,
  writeChecksums,
} from "../tools/release-build.mjs";
import { assetProblems, command as verifyCommand, filesSha256Problems } from "../tools/release-verify.mjs";

const root = join(import.meta.dirname, "..", "..");
const read = (rel: string) => readFileSync(join(root, rel), "utf8");

test("preflight refuses dirty tree, unpushed commit, battery power, and < 20 GB free disk", () => {
  const base = { isDirty: false, isPushed: true, isOnAcPower: true, freeDiskBytes: MIN_FREE_DISK_BYTES + 1 };
  assert.equal(runPreflight(base).ok, true);

  const dirty = runPreflight({ ...base, isDirty: true });
  assert.equal(dirty.ok, false);
  assert.match(dirty.problems.join("\n"), /working tree is dirty/);

  const unpushed = runPreflight({ ...base, isPushed: false });
  assert.equal(unpushed.ok, false);
  assert.match(unpushed.problems.join("\n"), /not pushed/);

  const battery = runPreflight({ ...base, isOnAcPower: false });
  assert.equal(battery.ok, false);
  assert.match(battery.problems.join("\n"), /battery power/);

  const lowDisk = runPreflight({ ...base, freeDiskBytes: MIN_FREE_DISK_BYTES - 1 });
  assert.equal(lowDisk.ok, false);
  assert.match(lowDisk.problems.join("\n"), /insufficient free disk space/);

  const allBad = runPreflight({ isDirty: true, isPushed: false, isOnAcPower: false, freeDiskBytes: 1024 });
  assert.equal(allBad.ok, false);
  assert.equal(allBad.problems.length, 4);
});

test("D45 isolated build env and Karya build plan use clean folders and --locked", () => {
  const iso = isolatedBuildEnv("/tmp/ks-iso-test");
  assert.equal(iso.env.RUSTC_WRAPPER, "");
  assert.equal(iso.env.SCCACHE_DIR, "");
  assert.equal(iso.env.STREAMFLIX_FFMPEG_CACHE, "");
  assert.ok(iso.env.CARGO_TARGET_DIR.includes("cargo-target"));
  assert.ok(iso.env.CARGO_HOME.includes("cargo-home"));

  const macPlan = buildPlan({ app: "karya-code", version: "1.6.0", commit: "a".repeat(40), os: "macos", workRoot: "/tmp/ks-mac" });
  const macNames = macPlan.steps.map((s: { name: string }) => s.name);
  assert.deepEqual(macNames, [
    "git-archive",
    "set-version",
    "cargo-build-app",
    "cargo-build-extensions",
    "make-app",
    "verify-mac-cert-match",
    "sign-app",
    "verify-signed",
    "pack-extensions",
    "make-dmg",
  ]);
  for (const s of macPlan.steps) {
    if (s.name.startsWith("cargo-build")) assert.ok(s.cmd.includes("--locked"), `${s.name} must pass --locked`);
  }
  assert.ok(macNames.indexOf("verify-mac-cert-match") < macNames.indexOf("sign-app"), "cert SHA-256 check runs before signing");

  const winPlan = buildPlan({ app: "karya-code", version: "1.6.0", commit: "a".repeat(40), os: "windows", workRoot: "/tmp/ks-win" });
  const winNames = winPlan.steps.map((s: { name: string }) => s.name);
  assert.ok(winNames.includes("make-msi"));
  assert.ok(winNames.includes("pack-extensions"));
  const msiStep = winPlan.steps.find((s: { name: string }) => s.name === "make-msi");
  assert.equal(msiStep.cmd[0], "C:\\Program Files\\Git\\bin\\bash.exe");
});

test("checksums and verifyOwnBuildFiles pass valid files and refuse tampered, missing, extra, or wrong digest", () => {
  const dir = mkdtempSync(join(tmpdir(), "ks-own-build-"));
  try {
    const filesDir = join(dir, "files");
    const metaDir = join(dir, "meta");
    mkdirSync(filesDir, { recursive: true });
    writeFileSync(join(filesDir, "ks-code-v1.6.0-macos-arm64.dmg"), "dmg-ok");
    writeFileSync(join(filesDir, "ks-code-v1.6.0-windows-x64.msi"), "msi-ok");

    const { sumsText, filesSha256 } = writeChecksums(filesDir, metaDir);
    assert.deepEqual(verifyOwnBuildFiles(filesDir, sumsText, filesSha256), []);

    // Tampered file
    writeFileSync(join(filesDir, "ks-code-v1.6.0-windows-x64.msi"), "msi-tampered");
    assert.match(verifyOwnBuildFiles(filesDir, sumsText, filesSha256).join("\n"), /tampered file ks-code-v1\.6\.0-windows-x64\.msi/);
    writeFileSync(join(filesDir, "ks-code-v1.6.0-windows-x64.msi"), "msi-ok");

    // Missing file
    unlinkSync(join(filesDir, "ks-code-v1.6.0-macos-arm64.dmg"));
    assert.match(verifyOwnBuildFiles(filesDir, sumsText, filesSha256).join("\n"), /missing file listed in SHA256SUMS: ks-code-v1\.6\.0-macos-arm64\.dmg/);
    writeFileSync(join(filesDir, "ks-code-v1.6.0-macos-arm64.dmg"), "dmg-ok");

    // Extra unlisted file
    writeFileSync(join(filesDir, "extra.bin"), "surprise");
    assert.match(verifyOwnBuildFiles(filesDir, sumsText, filesSha256).join("\n"), /unexpected file not listed in SHA256SUMS: extra\.bin/);
    unlinkSync(join(filesDir, "extra.bin"));

    // Wrong files-sha256 digest
    assert.match(verifyOwnBuildFiles(filesDir, sumsText, "f".repeat(64)).join("\n"), /files-sha256 mismatch/);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test("release-build dry-run self-check passes all assertions", () => {
  const res = runDryRunSelfCheck();
  assert.equal(res.ok, true, JSON.stringify(res.checks, null, 2));
  assert.ok(res.checks.length >= 6);
});

test("Mac signing cert SHA-256 verification refuses mismatches and invalid digests", () => {
  const a = "ab".repeat(32);
  const b = "cd".repeat(32);
  const formatted = a.toUpperCase().match(/.{2}/g)!.join(":");

  assert.equal(verifyMacCertMatch({ keychainCertSha256: a, installedAppCertSha256: formatted }).ok, true);

  const mismatch = verifyMacCertMatch({ keychainCertSha256: a, installedAppCertSha256: b });
  assert.equal(mismatch.ok, false);
  assert.match(mismatch.problem, /SHA-256 mismatch/);
  assert.match(mismatch.problem, /macOS permissions/);

  assert.equal(verifyMacCertMatch({ keychainCertSha256: "not-hex", installedAppCertSha256: a }).ok, false);
  assert.equal(verifyMacCertMatch({ keychainCertSha256: a, installedAppCertSha256: "" }).ok, false);
});

test("checkReferencedWorkflows requires all referenced workflows to share one exact commit SHA", () => {
  const sha1 = "1".repeat(40);
  const sha2 = "2".repeat(40);

  const ok = checkReferencedWorkflows({
    referenced_workflows: [
      { path: "kslabs-apps/ks-core/.github/workflows/tauri-app-release-check.yml@release", sha: sha1 },
      { path: "kslabs-apps/ks-core/.github/workflows/tauri-app-release-publish.yml@release", sha: sha1 },
      { path: "kslabs-apps/ks-core/.github/workflows/release-proofs.yml@release", sha: sha1 },
    ],
  }, sha1);
  assert.equal(ok.ok, true);
  assert.equal(ok.sha, sha1);
  assert.equal(ok.count, 3);

  const drift = checkReferencedWorkflows({
    referenced_workflows: [
      { path: "kslabs-apps/ks-core/.github/workflows/tauri-app-release-check.yml@release", sha: sha1 },
      { path: "kslabs-apps/ks-core/.github/workflows/release-proofs.yml@release", sha: sha2 },
    ],
  });
  assert.equal(drift.ok, false);
  assert.match(drift.problems.join("\n"), /multiple commit SHAs/);

  const wrongExpected = checkReferencedWorkflows({
    referenced_workflows: [
      { path: "kslabs-apps/ks-core/.github/workflows/tauri-app-release-check.yml@release", sha: sha1 },
    ],
  }, sha2);
  assert.equal(wrongExpected.ok, false);
  assert.match(wrongExpected.problems.join("\n"), /SHA mismatch/);

  assert.equal(checkReferencedWorkflows({ referenced_workflows: [] }).ok, false);
  assert.equal(checkReferencedWorkflows({}).ok, false);
  assert.equal(checkReferencedWorkflows({ referenced_workflows: [{ path: "x.yml", sha: "release" }] }).ok, false);
});

test("release-verify files command enforces files-sha256 digest and allows files-sha256 asset in draft", async () => {
  const dir = mkdtempSync(join(tmpdir(), "ks-rv-own-"));
  try {
    const filesDir = join(dir, "files");
    const metaDir = join(dir, "meta");
    mkdirSync(filesDir, { recursive: true });
    writeFileSync(join(filesDir, "ks-code-v1.6.0-macos-arm64.dmg"), "dmg-bytes");
    const { sumsText, filesSha256 } = writeChecksums(filesDir, metaDir);

    assert.deepEqual(filesSha256Problems(dir, filesSha256), []);
    assert.match(filesSha256Problems(dir, "0".repeat(64)).join("\n"), /digest mismatch/);
    assert.match(filesSha256Problems(dir, "bad").join("\n"), /invalid files-sha256/);

    const okProblems = await verifyCommand("files", {
      dir,
      repo: "kslabs-apps/karya-code",
      tag: "v1.6.0",
      version: "1.6.0",
      "files-sha256": filesSha256,
    });
    assert.deepEqual(okProblems, []);

    const badProblems = await verifyCommand("files", {
      dir,
      repo: "kslabs-apps/karya-code",
      tag: "v1.6.0",
      version: "1.6.0",
      "files-sha256": "e".repeat(64),
    });
    assert.match(badProblems.join("\n"), /digest mismatch/);

    const assetsOk = assetProblems({
      assets: [
        { name: "ks-code-v1.6.0-macos-arm64.dmg", digest: `sha256:${sumsText.slice(0, 64)}` },
        { name: "SHA256SUMS", digest: `sha256:${filesSha256}` },
        { name: "files-sha256", digest: "sha256:" + "a".repeat(64) },
      ],
    }, sumsText);
    assert.deepEqual(assetsOk, []);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test("tauri-app-release-publish.yml supports build-place github (default) and own", () => {
  const wf = read(".github/workflows/tauri-app-release-publish.yml");
  assert.match(wf, /\n      build-place:\n[\s\S]{0,300}?default: "github"\n/);
  assert.match(wf, /\n      files-sha256:\n[\s\S]{0,200}?default: ""\n/);
  assert.match(wf, /Download pre-uploaded draft release \(own build\)/);
  assert.match(wf, /Mac and Windows files were built on the owner's own computers\./);
  assert.match(wf, /if: inputs\.build-place != 'own' && \(inputs\.rehearsal != 'true' \|\| inputs\.production-commit != ''\)/);
  assert.match(wf, /Attestation of every file\n        if: \$\{\{ !cancelled\(\) && inputs\.build-place != 'own'/);
  assert.match(wf, /verify files \$\{KS_FILES_SHA256:\+--files-sha256 "\$KS_FILES_SHA256"\}/);

  // Confirm github mode keeps the attestation line intact.
  assert.match(wf, /each file also has a build-provenance attestation\./);
});

test("scripts/windows-build-setup.ps1 checks all required Spec 23 tools without Defender edits", () => {
  const ps1 = read("scripts/windows-build-setup.ps1");
  for (const needle of [
    "C:\\Program Files\\Git\\bin\\bash.exe",
    "node",
    "rustc",
    "cargo",
    "cmake",
    "vswhere.exe",
    "Microsoft.VisualStudio.Component.VC.Tools.x86.x64",
    "WiX Toolset v3.14",
    "C:\\msys64\\usr\\bin\\bash.exe",
    "C:\\Android\\Sdk",
    "ANDROID_HOME",
    "Temurin",
    "JAVA_HOME",
    "SymbolicLink",
    "MinFreeGB",
    "powercfg /getactivescheme",
    "PowerLineStatus",
  ]) {
    assert.ok(ps1.includes(needle), `windows-build-setup.ps1 missing check for ${needle}`);
  }
  assert.doesNotMatch(ps1, /Add-MpPreference|Set-MpPreference|DisableRealtimeMonitoring/i, "must never change Windows Defender");
  // Windows PowerShell 5.1 compatibility: no PS 7+ null-coalescing or null-conditional operators.
  assert.doesNotMatch(ps1, /\?\?|\?\./, "must stay compatible with Windows PowerShell 5.1");
});
