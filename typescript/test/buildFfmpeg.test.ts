// Validates .github/workflows/build-ffmpeg.yml, shared/ffmpeg-profiles.json,
// shared/ffmpeg-profile-flags.mjs, and specs/prebuilt-ffmpeg.md (ARC-011 / D79).
import { test } from "node:test";
import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import { existsSync, readFileSync } from "node:fs";
import { fileURLToPath } from "node:url";
import {
  REQUIRED_PROFILES,
  getProfileFlags,
  getSourceEnv,
  loadManifest,
  validateManifest,
} from "../../shared/ffmpeg-profile-flags.mjs";

const workflowUrl = new URL("../../.github/workflows/build-ffmpeg.yml", import.meta.url);
const manifestUrl = new URL("../../shared/ffmpeg-profiles.json", import.meta.url);
const helperUrl = new URL("../../shared/ffmpeg-profile-flags.mjs", import.meta.url);
const specUrl = new URL("../../specs/prebuilt-ffmpeg.md", import.meta.url);

const workflow = readFileSync(workflowUrl, "utf8");
const manifest = loadManifest(fileURLToPath(manifestUrl));
const jobsBlock = workflow.slice(workflow.indexOf("\njobs:\n") + "\njobs:\n".length);
const jobEntries = jobsBlock
  .split(/\n(?=  [a-z0-9-]+:\n)/)
  .map((block) => {
    const trimmed = block.replace(/^\n+/, "");
    const name = trimmed.slice(2, trimmed.indexOf(":"));
    return [name, trimmed] as const;
  });
const jobs = new Map(jobEntries);

test("build-ffmpeg.yml triggers only on workflow_dispatch", () => {
  const onSection = workflow.slice(workflow.indexOf("\non:\n"), workflow.indexOf("\npermissions:\n"));
  assert.match(onSection, /^\s{2}workflow_dispatch:/m);
  assert.doesNotMatch(onSection, /^\s{2}(push|pull_request|pull_request_target|schedule|workflow_call|workflow_run):/m);
  assert.match(onSection, /\bpublish_tag:/);
  assert.match(onSection, /\btarget:/);
});

test("all jobs run on named GitHub-hosted runners with zero self-hosted or -latest labels", () => {
  const allowed = new Set(["ubuntu-24.04", "macos-15", "windows-2025"]);
  const runsOnMatches = [...workflow.matchAll(/^\s+runs-on:\s*(.+)$/gm)];
  assert.ok(runsOnMatches.length >= 6, `expected at least 6 jobs, found ${runsOnMatches.length}`);
  for (const [, runnerRaw] of runsOnMatches) {
    const runner = runnerRaw.trim().replace(/^['"]|['"]$/g, "");
    assert.ok(allowed.has(runner), `unexpected runner: ${runner}`);
    assert.doesNotMatch(runner, /self-hosted/i);
    assert.doesNotMatch(runner, /-latest$/i);
  }
  assert.doesNotMatch(workflow, /self-hosted/i);
});

test("every uses: action is pinned to a 40-char commit SHA", () => {
  const usesMatches = [...workflow.matchAll(/^\s*(?:-\s*)?uses:\s*([^\s#]+)/gm)];
  assert.ok(usesMatches.length >= 15, `expected action references, found ${usesMatches.length}`);
  for (const [, ref] of usesMatches) {
    assert.match(ref, /^[^@]+@[0-9a-f]{40}$/, `action is not commit-pinned: ${ref}`);
  }
});

test("workflow checks out without persisted credentials", () => {
  const checkoutSteps = workflow.split("- name:").filter((s) => s.includes("actions/checkout@"));
  assert.equal(checkoutSteps.length, 6, "all 6 jobs must check out the repository");
  for (const step of checkoutSteps) {
    assert.match(step, /persist-credentials:\s*false/);
  }
});

test("workflow contains no --enable-gpl or --enable-nonfree flags and marks release --latest=false", () => {
  assert.doesNotMatch(workflow, /--enable-gpl\b/i);
  assert.doesNotMatch(workflow, /--enable-nonfree\b/i);
  assert.match(workflow, /CONFIG_\$\{flag\} 0/);
  assert.match(workflow, /gh release create "\$\{TAG\}"[\s\S]*--latest=false/);
});

test("workflow reads sources and flags from shared/ffmpeg-profile-flags.mjs without duplicated arrays", () => {
  assert.match(workflow, /node shared\/ffmpeg-profile-flags\.mjs check/);
  assert.match(workflow, /node shared\/ffmpeg-profile-flags\.mjs env/);
  for (const profile of REQUIRED_PROFILES) {
    assert.match(workflow, new RegExp(`node shared/ffmpeg-profile-flags\\.mjs flags ${profile}\\b`));
  }
  assert.doesNotMatch(workflow, /^  FFMPEG_SHA256:/m);
  assert.doesNotMatch(workflow, /^  ZLIB_SHA256:/m);
  assert.doesNotMatch(workflow, /\bCOMMON_ENCODERS=/);
  assert.doesNotMatch(workflow, /\bCOMMON_FILTERS=/);
  assert.doesNotMatch(workflow, /--enable-encoder=/);
  assert.doesNotMatch(workflow, /--enable-muxer=/);
  assert.doesNotMatch(workflow, /--enable-filter=/);
});

test("shared/ffmpeg-profiles.json passes validation with pinned SHA-256s and all 4 profiles", () => {
  validateManifest(manifest);
  const env = getSourceEnv(manifest);
  assert.equal(env.FFMPEG_VERSION, "9.1");
  assert.equal(env.FFMPEG_URL, "https://ffmpeg.org/releases/ffmpeg-9.1.tar.xz");
  assert.equal(env.FFMPEG_SHA256, "1a4d394ae63d190a526cd052eb4415c156b5c5e2df37efab41a7de0b8fde2433");
  assert.equal(env.ZLIB_VERSION, "1.3.2");
  assert.equal(env.ZLIB_URL, "https://github.com/madler/zlib/releases/download/v1.3.2/zlib-1.3.2.tar.xz");
  assert.equal(env.ZLIB_SHA256, "d7a0654783a4da529d1bb793b7ad9c3318020af77667bcae35f95d0e42a792f3");

  for (const profile of REQUIRED_PROFILES) {
    const flags = getProfileFlags(manifest, profile);
    assert.ok(flags.length >= 15, `expected configure flags for ${profile}`);
  }
});

test("validateManifest rejects GPL, nonfree, version3, bad SHA-256, HTTP URLs, and missing profiles", () => {
  const clone = () => JSON.parse(JSON.stringify(manifest));

  for (const badFlag of ["--enable-gpl", "--enable-nonfree", "--enable-version3"]) {
    const m = clone();
    m.profiles["griha-macos-arm64"].flags.push(badFlag);
    assert.throws(() => validateManifest(m), /disallowed LGPL-violating flag/i);
  }

  const badSha = clone();
  badSha.ffmpeg.sha256 = "not-a-sha";
  assert.throws(() => validateManifest(badSha), /sha256/i);

  const upperSha = clone();
  upperSha.zlib.sha256 = upperSha.zlib.sha256.toUpperCase();
  assert.throws(() => validateManifest(upperSha), /sha256/i);

  const httpUrl = clone();
  httpUrl.ffmpeg.url = "http://ffmpeg.org/releases/ffmpeg-9.1.tar.xz";
  assert.throws(() => validateManifest(httpUrl), /https/i);

  const missingProfile = clone();
  delete missingProfile.profiles["garuda-windows-x64"];
  assert.throws(() => validateManifest(missingProfile), /garuda-windows-x64/);
});

test("getProfileFlags preserves key platform flags for all 4 profiles", () => {
  const grihaMac = getProfileFlags(manifest, "griha-macos-arm64");
  assert.ok(grihaMac.includes("--enable-shared"));
  assert.ok(grihaMac.includes("--disable-static"));
  assert.ok(grihaMac.includes("--enable-videotoolbox"));
  assert.ok(grihaMac.includes("--enable-audiotoolbox"));
  assert.ok(grihaMac.includes("--install-name-dir=@rpath"));
  assert.ok(grihaMac.includes("--extra-ldexeflags=-Wl,-rpath,@executable_path"));
  assert.ok(grihaMac.some((f) => f === "--enable-encoder=aac,webvtt,mjpeg,pcm_s16le,h264_videotoolbox,hevc_videotoolbox"));
  assert.ok(grihaMac.some((f) => f === "--enable-filter=scale,crop,format,overlay,aresample,aformat,anull,null,setpts,fps,xstack,scale_vt"));

  const grihaWin = getProfileFlags(manifest, "griha-windows-x64");
  assert.ok(grihaWin.includes("--enable-shared"));
  assert.ok(grihaWin.includes("--disable-static"));
  assert.ok(grihaWin.includes("--enable-mediafoundation"));
  assert.ok(grihaWin.includes("--enable-ffnvcodec"));
  assert.ok(grihaWin.includes("--enable-nvenc"));
  assert.ok(grihaWin.includes("--enable-amf"));
  assert.ok(grihaWin.includes("--enable-d3d11va"));
  assert.ok(grihaWin.includes("--enable-dxva2"));
  assert.ok(grihaWin.some((f) => f === "--enable-encoder=aac,webvtt,mjpeg,pcm_s16le,h264_mf,hevc_mf,h264_nvenc,hevc_nvenc,h264_amf,hevc_amf"));

  const garudaMac = getProfileFlags(manifest, "garuda-macos-arm64");
  assert.ok(garudaMac.includes("--disable-shared"));
  assert.ok(garudaMac.includes("--enable-static"));
  assert.ok(garudaMac.includes("--enable-securetransport"));
  assert.ok(garudaMac.includes("--cc=clang -arch arm64"));
  assert.ok(garudaMac.includes("--extra-cflags=-mmacosx-version-min=11.0"));
  assert.ok(garudaMac.includes("--disable-gpl"));
  assert.ok(garudaMac.includes("--disable-nonfree"));

  const garudaWin = getProfileFlags(manifest, "garuda-windows-x64");
  assert.ok(garudaWin.includes("--disable-shared"));
  assert.ok(garudaWin.includes("--enable-static"));
  assert.ok(garudaWin.includes("--enable-cross-compile"));
  assert.ok(garudaWin.includes("--cross-prefix=x86_64-w64-mingw32-"));
  assert.ok(garudaWin.includes("--cc=x86_64-w64-mingw32-gcc-win32"));
  assert.ok(garudaWin.includes("--enable-schannel"));
  assert.ok(garudaWin.includes("--enable-w32threads"));
  assert.ok(garudaWin.includes("--disable-gpl"));
  assert.ok(garudaWin.includes("--disable-nonfree"));
});

test("ffmpeg-profile-flags.mjs CLI outputs valid check, env, and per-profile flags", () => {
  const helperPath = fileURLToPath(helperUrl);
  const checkOut = execFileSync(process.execPath, [helperPath, "check"], { encoding: "utf8" });
  assert.match(checkOut, /^OK: 4 FFmpeg profiles validated/);

  const envOut = execFileSync(process.execPath, [helperPath, "env"], { encoding: "utf8" }).trim().split("\n");
  assert.equal(envOut.length, 6);
  assert.ok(envOut.includes("FFMPEG_VERSION=9.1"));
  assert.ok(envOut.includes("ZLIB_VERSION=1.3.2"));

  for (const profile of REQUIRED_PROFILES) {
    const lines = execFileSync(process.execPath, [helperPath, "flags", profile], { encoding: "utf8" })
      .trim()
      .split("\n");
    assert.ok(lines.length >= 15, `expected flag lines for ${profile}`);
    assert.deepEqual(lines, getProfileFlags(manifest, profile));
  }
});

test("workflow verifies source SHA-256, generates SHA256SUMS, and attests build provenance", () => {
  assert.match(workflow, /sha256sum -c -/);
  assert.match(workflow, /shasum -a 256 -c -/);
  assert.match(workflow, /SHA256SUMS/);
  assert.match(workflow, /actions\/attest-build-provenance@[0-9a-f]{40}/);
  assert.match(workflow, /refusing to overwrite/i);
});

test("write permissions are scoped strictly to the publish job", () => {
  const header = workflow.slice(0, workflow.indexOf("\njobs:\n"));
  assert.doesNotMatch(header, /:\s*write\b/, "top-level permissions must be read-only");
  assert.ok(jobs.has("publish"), "publish job must exist");
  for (const [name, body] of jobs) {
    if (name === "publish") {
      assert.match(body, /contents:\s*write/);
      assert.match(body, /id-token:\s*write/);
      assert.match(body, /attestations:\s*write/);
    } else {
      assert.doesNotMatch(body, /:\s*write\b/, `job ${name} must not declare write permissions`);
    }
  }
});

test("specs/prebuilt-ffmpeg.md exists and documents SHA256SUMS and attestation", () => {
  assert.ok(existsSync(specUrl), "specs/prebuilt-ffmpeg.md must exist");
  const spec = readFileSync(specUrl, "utf8");
  assert.match(spec, /SHA256SUMS/);
  assert.match(spec, /attest/i);
  assert.match(spec, /LGPL/i);
});
