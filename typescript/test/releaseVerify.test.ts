// The release verification (typescript/tools/release-verify.mjs), and the order the release
// workflows keep: draft, verify with a read-only token, approval, publish.
import { test } from "node:test";
import assert from "node:assert/strict";
import { spawn, spawnSync } from "node:child_process";
import { createHash } from "node:crypto";
import { chmodSync, cpSync, existsSync, mkdirSync, mkdtempSync, readdirSync, readFileSync, writeFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { tmpdir } from "node:os";
import { fileURLToPath } from "node:url";
import { deflateRawSync } from "node:zlib";
import * as updater from "../src/appUpdate.ts";
// @ts-ignore: a plain JavaScript module
import { open, seal } from "../tools/release-seal.mjs";
// @ts-ignore: a plain JavaScript module
import { assetProblems, assertNoMacConflicts, assertNoWindowsConflicts, builtVersionProblems, classify, command, downloadBaseline, evidenceTable, findMacConflicts, findWindowsConflicts, formatMsiLog, importable, identityProblems, isTrayApp, macProgramProblems, parseSums, parseTaskkillPids, pretendRelease, previousRelease, programProblems, publishedProblems, quitProblems, readMsiLogTail, selfTestProblems, selfTestTargets, stopProcessTree, sumProblems, uninstallWindows, updaterProblems } from "../tools/release-verify.mjs";

const repo = { owner: "kumasumit", name: "ks-app" };
const hex = (s: string) => createHash("sha256").update(s).digest("hex");

function release(tag: string, names: string[], extra: Record<string, unknown> = {}) {
  return {
    tag_name: tag, draft: false, prerelease: false, ...extra,
    assets: names.map((name) => ({ name, size: name.length, digest: `sha256:${hex(name)}`, browser_download_url: `https://github.com/kumasumit/ks-app/releases/download/${tag}/${name}` })),
  };
}
const files = (v: string) => [`ks-app-v${v}.apk`, `ks-app-v${v}-google-tv.apk`, `ks-app-v${v}-macos-arm64.dmg`, `ks-app-v${v}-macos-x64.dmg`, `ks-app-v${v}-windows-x64.msi`];

test("each release file has a kind and a platform", () => {
  assert.deepEqual(files("1.0.0").map((f) => `${classify(f).kind} ${classify(f).platform}`), ["apk android", "apk google-tv", "dmg macos-arm64", "dmg macos-x64", "msi windows-x64"]);
  assert.deepEqual(classify("ks-app-extension-v1.0.0.zip"), { kind: "extension", platform: "chrome" });
  assert.equal(classify("ffmpeg-7.1.tar.xz"), null);
  assert.equal(classify("app-release.apk", "google-tv-v1.0.0").platform, "google-tv", "a TV-only app's APK");
});

function folder(contents: Record<string, string>): string {
  const dir = mkdtempSync(join(tmpdir(), "ks-verify-"));
  mkdirSync(join(dir, "files"));
  mkdirSync(join(dir, "meta"));
  for (const [name, text] of Object.entries(contents)) writeFileSync(join(dir, "files", name), text);
  writeFileSync(join(dir, "meta", "SHA256SUMS"), Object.entries(contents).map(([n, t]) => `${hex(t)}  ${n}\n`).join(""));
  return dir;
}

test("SHA256SUMS must match the files, and the release must hold exactly them", () => {
  const dir = folder({ "a.apk": "one", "b.dmg": "two" });
  assert.deepEqual(sumProblems(dir), []);
  writeFileSync(join(dir, "files", "a.apk"), "changed");
  writeFileSync(join(dir, "files", "c.msi"), "new");
  assert.match(sumProblems(dir).join(), /a\.apk does not match.*c\.msi is not in|c\.msi is not in.*a\.apk does not match/);

  const sums = `${hex("one")}  a.apk\n`;
  assert.equal(parseSums(sums).get("a.apk"), hex("one"));
  const good = { assets: [{ name: "a.apk", digest: `sha256:${hex("one")}` }, { name: "SHA256SUMS", digest: `sha256:${hex(sums)}` }] };
  assert.deepEqual(assetProblems(good, sums), []);
  assert.match(assetProblems({ assets: [good.assets[0]] }, sums).join(), /lacks SHA256SUMS/);
  assert.match(assetProblems({ assets: [...good.assets, { name: "x.exe" }] }, sums).join(), /unverified file: x\.exe/);
  assert.match(assetProblems({ assets: [{ name: "a.apk", digest: "sha256:00" }, good.assets[1]] }, sums).join(), /not the verified file/);
  // Publishing may add the update signature, and nothing else.
  const signed = { assets: [...good.assets, { name: "SHA256SUMS.sig", digest: `sha256:${hex("signature")}` }] };
  assert.deepEqual(assetProblems(signed, sums), []);
  assert.deepEqual(assetProblems(signed, sums, "signature"), []);
  assert.match(assetProblems(signed, sums, "another").join(), /SHA256SUMS\.sig in the release is not the verified file/);
  assert.match(assetProblems(good, sums, "signature").join(), /lacks SHA256SUMS\.sig/);
  assert.match(assetProblems({ assets: [...signed.assets, { name: "SHA256SUMS.asc" }] }, sums, "signature").join(), /unverified file/);
});

test("the previous release is the newest published one below this version with such a file", () => {
  const list = [
    release("v1.3.0", files("1.3.0")),
    release("v1.2.0", files("1.2.0"), { prerelease: true }),
    release("windows-v1.1.5", ["ks-app-v1.1.5-windows-x64.msi"]),
    release("v1.1.0", files("1.1.0")),
    release("v1.0.9", files("1.0.9"), { draft: true }),
  ];
  const find = (name: string) => previousRelease(list, "1.3.0", classify(name), updater);
  assert.equal(find("x.apk").version, "1.1.0", "not itself, a pre-release or a draft");
  assert.equal(find("x.apk").asset, "ks-app-v1.1.0.apk");
  assert.equal(find("x-windows-x64.msi").version, "1.1.5");
  assert.equal(previousRelease(list, "1.0.0", classify("x.apk"), updater), null, "a first release");
});

test("a TV-only app's own tags find its previous release", () => {
  const list = [release("google-tv-v1.1.0", ["app-release.apk"])];
  const target = classify("app-release.apk", "google-tv-v1.2.0");
  assert.equal(previousRelease(list, "1.2.0", target, updater).version, "1.1.0");
  const draft = release("google-tv-v1.2.0", ["app-release.apk"], { draft: true });
  assert.deepEqual(updaterProblems(updater, draft, list, repo, target, "app-release.apk", "1.2.0", "1.1.0", "u"), []);
});

test("this updater and the previous one must take the release", () => {
  const draft = release("v1.2.0", files("1.2.0"), { draft: true });
  const list = [release("v1.1.0", files("1.1.0"))];
  for (const name of files("1.2.0")) {
    assert.deepEqual(updaterProblems(updater, draft, list, repo, classify(name), name, "1.2.0", "1.1.0", "u"), [], name);
  }
  const apk = classify("x.apk");
  const marked = updaterProblems(updater, { ...draft, prerelease: true }, list, repo, apk, "ks-app-v1.2.0.apk", "1.2.0", "1.1.0", "u");
  assert.match(marked.join(), /pre-release/);
  assert.match(marked.join(), /finds 1\.1\.0, not 1\.2\.0/);
  const noDigest = { ...draft, assets: draft.assets.map((a) => ({ ...a, digest: null })) };
  assert.match(updaterProblems(updater, noDigest, list, repo, apk, "ks-app-v1.2.0.apk", "1.2.0", "1.1.0", "u").join(), /noInstaller|picks no file/);
  assert.deepEqual(builtVersionProblems(updater, "1.12.0"), []);
  assert.match(builtVersionProblems(updater, "1.12.0-dev+9d9a815").join(), /DEV build/);
});

test("production identities: com.ks, no DEV name, signed, and the same as before", () => {
  const good = { id: "com.ks.app", name: "KS App", cert: "aa", code: "10200" };
  assert.deepEqual(identityProblems("f", good, { ...good, code: "10100" }), []);
  assert.deepEqual(identityProblems("f", { name: "KS App", upgradeCode: "{1}" }, null), []);
  assert.match(identityProblems("f", { ...good, id: "com.ks.app.dev" }).join(), /DEV or debug ID/);
  assert.match(identityProblems("f", { ...good, name: "KS App DEV" }).join(), /DEV name/);
  assert.match(identityProblems("f", { ...good, cert: "" }).join(), /not signed/);
  assert.match(identityProblems("f", good, { ...good, cert: "bb", code: "10100" }).join(), /signing certificate is aa/);
  assert.match(identityProblems("f", good, good).join(), /versionCode 10200 is not above/);
  assert.match(identityProblems("f", { name: "KS App", upgradeCode: "{2}" }, { name: "KS App", upgradeCode: "{1}" }).join(), /UpgradeCode/);
});

function zipFiles(entries: Record<string, Buffer>): Buffer {
  const parts: Buffer[] = [], central: Buffer[] = [];
  let at = 0;
  for (const [name, data] of Object.entries(entries)) {
    const packed = deflateRawSync(data);
    const local = Buffer.alloc(30);
    local.writeUInt32LE(0x04034b50, 0);
    local.writeUInt16LE(8, 8);
    local.writeUInt32LE(packed.length, 18);
    local.writeUInt16LE(name.length, 26);
    const entry = Buffer.alloc(46);
    entry.writeUInt32LE(0x02014b50, 0);
    entry.writeUInt16LE(8, 10);
    entry.writeUInt32LE(packed.length, 20);
    entry.writeUInt16LE(name.length, 28);
    entry.writeUInt32LE(at, 42);
    parts.push(local, Buffer.from(name), packed);
    central.push(entry, Buffer.from(name));
    at += 30 + name.length + packed.length;
  }
  const dir = Buffer.concat(central);
  const end = Buffer.alloc(22);
  end.writeUInt32LE(0x06054b50, 0);
  end.writeUInt16LE(Object.keys(entries).length, 10);
  end.writeUInt32LE(dir.length, 12);
  end.writeUInt32LE(at, 16);
  return Buffer.concat([...parts, dir, end]);
}

test("renamed-from allows declared prior product names and rejects invalid ones", async () => {
  for (const [nowName, beforeName, renamedFrom] of [
    ["Garuda Downloader", "KS Download Manager", "KS Download Manager"],
    ["Potli Zip", "KS ZipExtractor", "KS Zip, KS ZipExtractor"],
    ["Agni Forge", "KS Forge", "KS Forge"],
    ["Garuda Downloader", "Garuda Downloader", "KS Download Manager"],
  ]) {
    assert.deepEqual(identityProblems("f", { id: "com.ks.app", name: nowName, cert: "aa", code: "10200" }, { id: "com.ks.app", name: beforeName, cert: "aa", code: "10100" }, renamedFrom), []);
  }
  assert.match(identityProblems("f", { id: "com.ks.app", name: "Garuda Downloader" }, { id: "com.ks.app", name: "Other App" }, "KS Download Manager").join(), /production identities never change/);
  assert.match(identityProblems("f", { id: "com.ks.new", name: "Potli Zip" }, { id: "com.ks.old", name: "KS ZipExtractor" }, "KS ZipExtractor").join(), /the ID is com\.ks\.new/);
  assert.match(identityProblems("f", { name: "Agni Forge", upgradeCode: "{2}" }, { name: "KS Forge", upgradeCode: "{1}" }, "KS Forge").join(), /UpgradeCode/);

  for (const invalid of ["", "   ", "KS App, ", ", KS App", "KS App, , Old", "KS App | Old", "KS App\nOld", "KS App DEV", "Old Debug", []]) {
    assert.throws(() => identityProblems("f", { name: "Garuda Downloader" }, { name: "KS Download Manager" }, invalid as any), /renamed-from/);
  }

  const dir = mkdtempSync(join(tmpdir(), "ks-rename-"));
  const ext = (name: string) => zipFiles({ "manifest.json": Buffer.from(JSON.stringify({ name, version: "1.2.0" })) });
  const fileName = "garuda-downloader-extension-v1.2.0.zip";
  mkdirSync(join(dir, "files"));
  mkdirSync(join(dir, "meta"));
  mkdirSync(join(dir, "previous", fileName), { recursive: true });
  writeFileSync(join(dir, "files", fileName), ext("Garuda Downloader"));
  writeFileSync(join(dir, "previous", fileName, "ks-download-manager-extension-v1.1.0.zip"), ext("KS Download Manager"));

  const base = { dir, previous: join(dir, "previous"), repo: "kumasumit/garuda-downloader", tag: "v1.2.0", version: "1.2.0", only: ["extension"] };
  assert.deepEqual(await command("identity", { ...base, "renamed-from": "KS Download Manager" }), []);
  assert.deepEqual(await command("identity", { ...base, "renamed-from": "Garuda, KS Download Manager" }), []);
  assert.match((await command("identity", base)).join(), /production identities never change/);
  assert.match((await command("identity", { ...base, "renamed-from": "KS ZipExtractor" })).join(), /production identities never change/);
  await assert.rejects(command("identity", { ...base, "renamed-from": "KS Download Manager, " }), /renamed-from/);

  const tool = fileURLToPath(new URL("../tools/release-verify.mjs", import.meta.url));
  const cli = (...extra: string[]) => spawnSync(process.execPath, [tool, "identity", "--dir", dir, "--previous", join(dir, "previous"), "--repo", base.repo, "--tag", base.tag, "--version", base.version, "--only", "extension", ...extra], { encoding: "utf8" });
  assert.equal(cli("--renamed-from", "KS Download Manager").status, 0);
  assert.equal(cli().status, 1);
  for (const bad of ["", "   ", "KS App, ", "KS App DEV"]) {
    const r = cli("--renamed-from", bad);
    assert.equal(r.status, 2, JSON.stringify(bad));
    assert.match(r.stderr, /renamed-from/);
  }
  assert.equal(cli("--renamed-from").status, 2);
});

test("after publishing: published, no pre-release, and latest only for a plain tag", () => {
  const ok = { draft: false, prerelease: false };
  assert.deepEqual(publishedProblems(ok, { tag_name: "v1.2.0" }, "v1.2.0"), []);
  assert.deepEqual(publishedProblems(ok, { tag_name: "v1.2.0" }, "mac-v1.3.0"), []);
  assert.match(publishedProblems({ draft: true, prerelease: true }, { tag_name: "v1.1.0" }, "v1.2.0").join(), /still a draft.*pre-release.*latest release is v1\.1\.0/);
  assert.match(publishedProblems(ok, { tag_name: "mac-v1.3.0" }, "mac-v1.3.0").join(), /marked latest/);
  // Single-platform repository (e.g. Kavach Vault android-v* only): latest is expected.
  assert.deepEqual(
    publishedProblems(ok, { tag_name: "android-v1.4.0" }, "android-v1.4.0", [
      { tag_name: "android-v1.3.0", draft: false, prerelease: false },
      { tag_name: "android-v1.4.0", draft: false, prerelease: false },
    ]),
    [],
  );
  // Plain or other-platform release exists: single-platform tag marked latest must still fail.
  assert.match(
    publishedProblems(ok, { tag_name: "android-v1.4.0" }, "android-v1.4.0", [
      { tag_name: "v1.2.0", draft: false, prerelease: false },
      { tag_name: "android-v1.4.0", draft: false, prerelease: false },
    ]).join(),
    /marked latest/,
  );
  assert.match(
    publishedProblems(ok, { tag_name: "android-v1.4.0" }, "android-v1.4.0", [
      { tag_name: "mac-v1.2.0", draft: false, prerelease: false },
      { tag_name: "android-v1.4.0", draft: false, prerelease: false },
    ]).join(),
    /marked latest/,
  );
});

test("published command checks whether any published plain v* release exists", async () => {
  const bin = mkdtempSync(join(tmpdir(), "ks-gh-pub-"));
  const state = join(bin, "state.json");
  writeFileSync(join(bin, "gh"), `#!/usr/bin/env node
const fs = require("node:fs");
const s = JSON.parse(fs.readFileSync(${JSON.stringify(state)}, "utf8"));
const p = process.argv[3];
if (p.endsWith("/releases?per_page=100")) process.stdout.write(JSON.stringify(s.list));
else if (p.endsWith("/releases/latest")) {
  if (s.latestError) { process.stderr.write(s.latestError + "\\n"); process.exit(1); }
  process.stdout.write(JSON.stringify(s.latest));
} else process.stdout.write(JSON.stringify(s.release));
`, { mode: 0o755 });
  const o = { repo: "kumasumit/ks-app", tag: "android-v1.5.0", version: "1.5.0" };
  const path = process.env.PATH;
  process.env.PATH = `${bin}:${path}`;
  try {
    // Platform-only repo with /releases/latest returning that platform tag (Kavach android-v1.6.0 / v1.7.0).
    writeFileSync(state, JSON.stringify({
      list: [{ tag_name: "android-v1.5.0", draft: false, prerelease: false }, { tag_name: "v0.9.0", draft: true, prerelease: false }, { tag_name: "v0.8.0", draft: false, prerelease: true }],
      latest: { tag_name: "android-v1.5.0" },
      release: { tag_name: "android-v1.5.0", draft: false, prerelease: false },
    }));
    assert.deepEqual(await command("published", o), []);

    // Platform-only repo where GitHub returns HTTP 404 for /releases/latest (Kavach android-v1.5.0, run 50194417442).
    writeFileSync(state, JSON.stringify({
      list: [{ tag_name: "android-v1.5.0", draft: false, prerelease: false }],
      latestError: "gh: Not Found (HTTP 404)",
      release: { tag_name: "android-v1.5.0", draft: false, prerelease: false },
    }));
    assert.deepEqual(await command("published", o), []);

    // Real API failure (HTTP 500) on /releases/latest is NOT masked even for platform-only repos.
    writeFileSync(state, JSON.stringify({
      list: [{ tag_name: "android-v1.5.0", draft: false, prerelease: false }],
      latestError: "gh: Internal Server Error (HTTP 500)",
      release: { tag_name: "android-v1.5.0", draft: false, prerelease: false },
    }));
    await assert.rejects(command("published", o), /Command failed/);

    // Plain v* release with HTTP 404 on /releases/latest is NOT masked.
    writeFileSync(state, JSON.stringify({
      list: [{ tag_name: "v1.5.0", draft: false, prerelease: false }],
      latestError: "gh: Not Found (HTTP 404)",
      release: { tag_name: "v1.5.0", draft: false, prerelease: false },
    }));
    await assert.rejects(command("published", { ...o, tag: "v1.5.0" }), /Command failed/);

    // When a plain v* release exists, HTTP 404 on /releases/latest is NOT masked for a platform tag either.
    writeFileSync(state, JSON.stringify({
      list: [{ tag_name: "v1.4.0", draft: false, prerelease: false }, { tag_name: "android-v1.5.0", draft: false, prerelease: false }],
      latestError: "gh: Not Found (HTTP 404)",
      release: { tag_name: "android-v1.5.0", draft: false, prerelease: false },
    }));
    await assert.rejects(command("published", o), /Command failed/);

    // Missing/changed files in `files` command still fail loudly (Spec 03 §3).
    const changedDir = folder({ "ks-app-v1.5.0.apk": "good" });
    writeFileSync(join(changedDir, "files", "ks-app-v1.5.0.apk"), "tampered");
    assert.match((await command("files", { ...o, dir: changedDir })).join(), /does not match SHA256SUMS/);
    const missingDir = folder({ "ks-app-v1.5.0.apk": "good", "ks-app-v1.5.0-extra.apk": "extra" });
    writeFileSync(join(missingDir, "meta", "SHA256SUMS"), readFileSync(join(missingDir, "meta", "SHA256SUMS"), "utf8"));
    const draftMissing = pretendRelease(missingDir, o.repo, o.tag);
    draftMissing.assets = draftMissing.assets.filter((a) => a.name !== "ks-app-v1.5.0-extra.apk");
    writeFileSync(join(missingDir, "meta", "release.json"), JSON.stringify(draftMissing));
    assert.match((await command("files", { ...o, dir: missingDir })).join(), /lacks ks-app-v1\.5\.0-extra\.apk/);
  } finally {
    process.env.PATH = path;
  }
});

test("Windows evidence is written as a table", () => {
  const table = evidenceTable("x/app-v1.0.0-windows-x64.msi", [["install", true], ["uninstall", false]]);
  assert.match(table, /### Windows evidence: app-v1\.0\.0-windows-x64\.msi/);
  assert.match(table, /\| install \| passed \|\n\| uninstall \| \*\*failed\*\* \|/);
});

test("release notes call the beta platforms Beta, and only those the release holds", () => {
  const script = (name: string) => {
    const w = readFileSync(new URL(`../../.github/workflows/${name}`, import.meta.url), "utf8");
    return w.slice(w.indexOf("# release-beta script: begin"), w.indexOf("# release-beta script: end"));
  };
  const run = (name: string, env: Record<string, string>) =>
    spawnSync("bash", ["-eo", "pipefail", "-c", script(name)], { encoding: "utf8", env: { PATH: process.env.PATH, ...env } });
  const kotlin = (BETA: string, PLATFORM: string, MAC = "true", WINDOWS = "true") =>
    run("kotlin-app-release.yml", { BETA, PLATFORM, MAC, WINDOWS, ANDROID: "true" });
  const all = kotlin("windows", "all");
  assert.equal(all.status, 0, all.stderr);
  assert.equal(all.stdout.match(/Beta/g)?.length, 1);
  assert.match(all.stdout, /\*\*Windows: Beta\*\*/);
  assert.equal(kotlin("", "all").stdout, "");
  assert.equal(kotlin("windows", "mac", "true", "false").stdout, "", "a Mac release says nothing about Windows");
  const tauri = (KS_BETA: string, KS_PLATFORM: string) => run("tauri-app-release-publish.yml", { KS_BETA, KS_PLATFORM }).stdout;
  assert.match(tauri("windows", "all"), /\*\*Windows: Beta\*\*/);
  assert.equal(tauri("windows", "mac"), "");
});

test("known limits go into the notes, a platform's only with that platform", () => {
  const w = readFileSync(new URL("../../.github/workflows/kotlin-app-release.yml", import.meta.url), "utf8");
  const script = w.slice(w.indexOf("# release-limits script: begin"), w.indexOf("# release-limits script: end"));
  const run = (LIMITS: string, WINDOWS: string, PLATFORM = "all") => {
    const r = spawnSync("bash", ["-eo", "pipefail", "-c", script], { encoding: "utf8", env: { PATH: process.env.PATH, LIMITS, WINDOWS, PLATFORM, MAC: "true", ANDROID: "true" } });
    assert.equal(r.status, 0, r.stderr);
    return r.stdout;
  };
  const limits = "Works offline only.\nwindows: Without NVIDIA or AMD, conversion may run in software; `$(echo x)` stays text.\n\n";
  assert.equal(run(limits, "true"), "- Known limit: Works offline only.\n- Known limit (Windows): Without NVIDIA or AMD, conversion may run in software; `$(echo x)` stays text.\n");
  assert.equal(run(limits, "false", "mac"), "- Known limit: Works offline only.\n");
  assert.equal(run("", "true"), "");
});

test("the files and updater commands on a release folder", async () => {
  const contents = Object.fromEntries(files("1.2.0").filter((n) => !n.includes("macos-x64")).map((n) => [n, n]));
  const dir = folder(contents);
  const o = { dir, repo: "kumasumit/ks-app", tag: "v1.2.0", version: "1.2.0" };
  writeFileSync(join(dir, "meta", "releases.json"), JSON.stringify([release("v1.1.0", files("1.1.0"))]));
  assert.deepEqual(await command("files", o), []);
  assert.deepEqual(await command("updater", o), []);
  const draft = pretendRelease(dir, o.repo, o.tag);
  draft.assets.push({ name: "SHA256SUMS", digest: `sha256:${hex(readFileSync(join(dir, "meta", "SHA256SUMS"), "utf8"))}` } as any);
  writeFileSync(join(dir, "meta", "release.json"), JSON.stringify(draft));
  assert.deepEqual(await command("files", o), []);
  const intel = folder({ "ks-app-v1.2.0-macos-x64.dmg": "x" });
  assert.match((await command("files", { ...o, dir: intel })).join(), /Apple silicon \(arm64\) only/);
  writeFileSync(join(dir, "meta", "release.json"), JSON.stringify({ ...draft, draft: false, prerelease: true }));
  assert.match((await command("files", o)).join(), /not a draft.*pre-release/);
});

test("a production rehearsal builds only a commit of main, never publishes and makes no tag", () => {
  for (const name of ["kotlin-app-release.yml", "tauri-app-release-check.yml"]) {
    const text = readFileSync(new URL(`../../.github/workflows/${name}`, import.meta.url), "utf8");
    assert.match(text, /merge-base --is-ancestor "\$COMMIT" origin\/main \|\| /, name);
    assert.doesNotMatch(text, /origin\/dev/, name);
  }
  const kotlin = readFileSync(new URL("../../.github/workflows/kotlin-app-release.yml", import.meta.url), "utf8");
  assert.match(kotlin, /echo "draft_tag=ks-rehearsal-\$GITHUB_RUN_ID"/);
  assert.equal(kotlin.match(/ref: \$\{\{ github\.event_name == 'workflow_dispatch' && inputs\.production-commit \|\| '' \}\}/g)?.length, 5, "every build, and the emulator self-test, checks out that commit");
  assert.doesNotMatch(kotlin, /release == 'true' && secrets\./, "the production key goes with prod, not only a tag");
});

test("the shared repository is named once per workflow, and the signer is the repository it runs from", () => {
  const publishes = ["kotlin-app-release.yml", "tauri-app-release-publish.yml", "own-release-publish.yml"];
  for (const name of ["kotlin-app-release.yml", "tauri-app-release-check.yml", "tauri-app-release-publish.yml", "tauri-app-release-approve.yml", "own-release-publish.yml", "ks-utility-bump.yml", "notify-apps.yml"]) {
    const code = readFileSync(new URL(`../../.github/workflows/${name}`, import.meta.url), "utf8").split("\n").filter((l) => !/^\s*#/.test(l) && !/^\s*description:/.test(l)).join("\n");
    assert.deepEqual(code.match(/[^\n]*(?:kumasumit|kslabs-apps)\/[^\n]*/g) ?? [], name === "notify-apps.yml" ? [] : ["  KS_UTILITY_REPO: kslabs-apps/ks-core", ...(publishes.includes(name) ? ["  KS_SITE_REPO: kslabs-apps/kslabs-apps.github.io"] : [])], name);
  }
  for (const name of ["kotlin-app-release.yml", "tauri-app-release-publish.yml"]) {
    const step = jobs(name).get("verify-release")!.split("\n      - ").find((s) => /gh attestation verify/.test(s))!;
    assert.match(step, /SIGNER: \$\{\{ job\.workflow_repository \|\| env\.KS_UTILITY_REPO \}\}/, name);
    assert.ok(step.includes(`--signer-workflow "$SIGNER/.github/workflows/${name}"`), name);
  }
});

test("a production rehearsal is approved before signing, and keeps no signed file as an artifact", () => {
  const kotlin = jobs("kotlin-app-release.yml");
  // Which job waits for which approval: releaseSecrets.test.ts.
  assert.match(kotlin.get("android")!, /\n    environment: \$\{\{ needs\.version\.outputs\.prod == 'true' && 'production' \|\| '' \}\}\n/);
  // Every job that uploads signed Android files seals them first.
  for (const [job, dir] of [["android", "dist"], ["draft", "release/files"]]) {
    const text = kotlin.get(job)!;
    const seal = text.lastIndexOf(`release-seal.mjs" seal ${dir}`);
    assert.ok(seal > 0 && seal < text.lastIndexOf("actions/upload-artifact"), `${job} seals before it uploads`);
  }
  assert.match(kotlin.get("draft")!, /release-seal\.mjs" open dist/);
  assert.match(kotlin.get("verify-release")!, /release-seal\.mjs" open release\/files[\s\S]*verify files/);
});

test("sealing hides a signed file and opening gives it back", () => {
  const dir = mkdtempSync(join(tmpdir(), "ks-seal-"));
  writeFileSync(join(dir, "a.apk"), "signed apk");
  writeFileSync(join(dir, "a.aab"), "signed aab");
  writeFileSync(join(dir, "a.dmg"), "a disk image");
  const env = { KS_SEAL: "keystore", GITHUB_RUN_ID: "7" };
  assert.deepEqual(seal(dir, env).sort(), ["a.aab", "a.apk"]);
  assert.deepEqual(readdirSync(dir).sort(), ["a.aab.sealed", "a.apk.sealed", "a.dmg"]);
  assert.doesNotMatch(readFileSync(join(dir, "a.apk.sealed"), "latin1"), /signed apk/);
  assert.throws(() => open(dir, { ...env, GITHUB_RUN_ID: "8" }), "another run's key opens nothing");
  open(dir, env);
  assert.equal(readFileSync(join(dir, "a.apk"), "utf8"), "signed apk");
  assert.throws(() => seal(dir, { GITHUB_RUN_ID: "7" }), /KS_SEAL/, "no key: it stops, and nothing goes out in the clear");
});

/** The jobs of a workflow: name and text. */
function jobs(name: string): Map<string, string> {
  const text = readFileSync(new URL(`../../.github/workflows/${name}`, import.meta.url), "utf8");
  const parts = text.slice(text.indexOf("\njobs:\n")).split(/\n  (?=[\w-]+:\n)/).slice(1);
  return new Map(parts.map((p) => [p.slice(0, p.indexOf(":")), p]));
}

test("both release workflows: draft, verify read-only, approve, publish", () => {
  for (const name of ["kotlin-app-release.yml", "tauri-app-release-publish.yml"]) {
    const all = jobs(name);
    assert.match(all.get("draft")!, /gh release create .*--draft /, name);
    for (const [job, text] of all) {
      assert.equal(/gh release create/.test(text), job === "draft", `${name} ${job}: only the draft job creates a release`);
      assert.equal(/\n    environment: production/.test(text), job === "publish" || job === "approve", `${name} ${job}: approval before the build and at publish`);
      if (job.startsWith("verify-")) {
        assert.doesNotMatch(text, /: write\b/, `${name} ${job} is read-only`);
        assert.match(all.get("publish")!, new RegExp(`needs\\.${job}\\.result == 'success'`), `${name}: publish waits for ${job}`);
        // The step that runs the app has no token.
        for (const step of text.split("\n      - ")) if (/verify start/.test(step)) assert.doesNotMatch(step, /GH_TOKEN|github\.token/, `${name} ${job}`);
      }
    }
    // The one file publishing adds is the update signature.
    const publish = all.get("publish")!.replace('gh release upload "$KS_TAG" release/meta/SHA256SUMS.sig --clobber', "");
    assert.doesNotMatch(publish, /upload-artifact|gradlew|gh release (create|upload)/, `${name}: nothing is rebuilt or replaced`);
    // The update key: only behind the approval, and never in a step that also holds a token.
    let held = 0;
    for (const [job, text] of all) {
      for (const step of text.split("\n      - ")) {
        if (!step.includes("secrets.KS_UPDATE_KEY")) continue;
        held++;
        assert.ok(job === "approve" || job === "publish", `${name} ${job} reads the update key`);
        assert.doesNotMatch(step, /GH_TOKEN|github\.token|upload/, `${name} ${job}: the key's step only signs`);
      }
    }
    assert.equal(held, name.startsWith("kotlin") ? 2 : 1, `${name}: the approval (Tauri: its own workflow) and the publishing step hold the key`);
    assert.match(all.get("publish")!, /verify unchanged[\s\S]*gh release edit .*--draft=false --prerelease=false[\s\S]*verify published[\s\S]*verify baseline/);
    assert.match(all.get("publish")!, /release-meta/, `${name}: publish downloads only tiny release-meta`);
    assert.doesNotMatch(all.get("publish")!, /release-files/, `${name}: publish never downloads full release-files`);
    assert.equal(all.has("baseline"), false, `${name}: baseline is folded into publish (no separate runner)`);
    assert.match(all.get("discard")!, /gh release delete/);
    // A production rehearsal: its draft has its own name, is always deleted, and publishing needs a tag.
    assert.match(all.get("draft")!, /ks-rehearsal-\$GITHUB_RUN_ID|draft_tag/);
    assert.doesNotMatch(all.get("draft")!, /gh release create [^\n]*--target/, "a target with other workflow files is refused (HTTP 403)");
    assert.match(all.get("publish")!, name.startsWith("kotlin") ? /outputs\.release == 'true'/ : /github\.ref_type == 'tag'/);
  }
});

test("the download baseline holds the counts at publishing and what the run downloaded", () => {
  const release = { tag_name: "v1.1.0", assets: [{ name: "a.apk", download_count: 0 }, { name: "SHA256SUMS", download_count: 1 }, { name: "download-baseline.json", download_count: 9 }] };
  const old = { release: "v1.0.0", file: "a.apk" };
  assert.deepEqual(downloadBaseline(release, [old, old], new Date(0)), {
    tag: "v1.1.0", recordedAt: "1970-01-01T00:00:00.000Z",
    files: { "a.apk": 0, SHA256SUMS: 1 }, earlier: [{ ...old, count: 2 }],
  });
  assert.equal(classify("download-baseline.json", "v1.1.0"), null, "never an installable file");
});

test("the baseline command attaches the record once", { skip: process.platform === "win32" }, async () => {
  const dir = folder({ "ks-app-v1.2.0.apk": "new" });
  writeFileSync(join(dir, "meta", "releases.json"), JSON.stringify([release("v1.1.0", files("1.1.0"))]));
  const bin = mkdtempSync(join(tmpdir(), "ks-gh-"));
  const answer = join(bin, "release.json"), log = join(bin, "log");
  writeFileSync(join(bin, "gh"), `#!/bin/sh\necho "$*" >> "${log}"\n[ "$1" != api ] || cat "${answer}"\n`, { mode: 0o755 });
  const published = { tag_name: "v1.2.0", assets: [{ name: "ks-app-v1.2.0.apk", download_count: 0 }] };
  const o = { dir, repo: "kumasumit/ks-app", tag: "v1.2.0", version: "1.2.0" };
  const path = process.env.PATH;
  process.env.PATH = `${bin}:${path}`;
  try {
    writeFileSync(answer, JSON.stringify(published));
    assert.deepEqual(await command("baseline", o), []);
    const record = JSON.parse(readFileSync(join(dir, "meta", "download-baseline.json"), "utf8"));
    assert.deepEqual(record.files, { "ks-app-v1.2.0.apk": 0 });
    assert.deepEqual(record.earlier, [{ release: "v1.1.0", file: "ks-app-v1.1.0.apk", count: 1 }]);
    assert.match(readFileSync(log, "utf8"), /release upload v1\.2\.0 .*download-baseline\.json --repo kumasumit\/ks-app/);
    writeFileSync(log, "");
    writeFileSync(answer, JSON.stringify({ ...published, assets: [{ name: "download-baseline.json" }] }));
    assert.deepEqual(await command("baseline", o), []);
    assert.doesNotMatch(readFileSync(log, "utf8"), /upload/);
  } finally {
    process.env.PATH = path;
  }
  // Baseline also works with meta/ alone (no files/ directory), as publish downloads release-meta only.
  const metaOnly = mkdtempSync(join(tmpdir(), "ks-meta-only-"));
  mkdirSync(join(metaOnly, "meta"));
  writeFileSync(join(metaOnly, "meta", "SHA256SUMS"), `${hex("new")}  ks-app-v1.2.0.apk\n`);
  writeFileSync(join(metaOnly, "meta", "releases.json"), JSON.stringify([release("v1.1.0", files("1.1.0"))]));
  try {
    process.env.PATH = `${bin}:${path}`;
    writeFileSync(log, "");
    writeFileSync(answer, JSON.stringify(published));
    assert.deepEqual(await command("baseline", { ...o, dir: metaOnly }), []);
    const record = JSON.parse(readFileSync(join(metaOnly, "meta", "download-baseline.json"), "utf8"));
    assert.deepEqual(record.earlier, [{ release: "v1.1.0", file: "ks-app-v1.1.0.apk", count: 1 }]);
  } finally {
    process.env.PATH = path;
  }
});

test("no shared workflow downloads a release's own files, and only production runs fetch earlier ones", () => {
  for (const name of ["kotlin-app-release.yml", "tauri-app-release-publish.yml"]) {
    const text = readFileSync(new URL(`../../.github/workflows/${name}`, import.meta.url), "utf8");
    assert.doesNotMatch(text, /gh release download/, name);
    for (const step of text.split("\n      - name: ").filter((s) => /verify previous /.test(s))) {
      assert.match(step, /outputs\.prod == 'true'|inputs\.production-commit != ''|\[ -n "\$KS_MODE" \] \|\|/, `${name}: ${step.split("\n")[0]}`);
    }
    assert.match(text, /verify published[\s\S]*verify baseline/, name);
  }
});

test("release speedups: ks-tools shared once, PROD restores read-only Gradle deps with --no-build-cache, emulator image cached", () => {
  const kotlin = readFileSync(new URL("../../.github/workflows/kotlin-app-release.yml", import.meta.url), "utf8");
  assert.match(kotlin, /name: \$\{\{ steps\.variant\.outputs\.prefix \}\}ks-tools/);
  assert.equal(kotlin.match(/Restore Gradle dependency downloads \(read-only, PROD\)/g)?.length, 3);
  assert.equal(kotlin.match(/needs\.version\.outputs\.prod == 'true' && '--no-build-cache'/g)?.length, 4);
  assert.match(kotlin, /Cache Android emulator system image/);
  const tauri = readFileSync(new URL("../../.github/workflows/tauri-app-release-publish.yml", import.meta.url), "utf8");
  assert.match(tauri, /ks-tools/);
  assert.match(tauri, /compression-level: 0/);
});

test("stopProcessTree waits for Windows taskkill descendants and real child exit", async () => {
  assert.deepEqual(
    parseTaskkillPids("SUCCESS: The process with PID 412 (child of PID 100) has been terminated.\nSUCCESS: The process with PID 100 (child of PID 1) has been terminated.\n"),
    [412, 100],
  );
  const calls: string[] = [];
  const aliveCounts = new Map<number, number>([[100, 1], [200, 2], [300, 0]]);
  let exitedResolved = false;
  const child = { pid: 100, kill() { calls.push("sigkill"); } } as any;
  const exited = new Promise<void>((done) => setTimeout(() => { exitedResolved = true; done(); }, 10));
  await stopProcessTree(child, exited, {
    platform: "win32",
    ps: () => "100,200",
    runFn: (cmd: string, args: string[]) => {
      calls.push(`${cmd} ${args.join(" ")}`);
      return "SUCCESS: The process with PID 300 (child of PID 200) has been terminated.";
    },
    isAlive: (pid: number) => {
      const left = aliveCounts.get(pid) ?? 0;
      aliveCounts.set(pid, Math.max(0, left - 1));
      return left > 0;
    },
    pollMs: 5,
    timeoutMs: 2000,
  });
  assert.equal(exitedResolved, true);
  assert.deepEqual(calls, ["taskkill /PID 100 /T /F"]);
  assert.equal(aliveCounts.get(200), 0, "waited until descendant PID exited");

  const realChild = spawn(process.execPath, ["-e", "setInterval(() => {}, 1000)"], { stdio: "ignore" });
  let realDone = false;
  const realExited = new Promise<void>((done) => realChild.once("exit", () => { realDone = true; done(); }));
  await stopProcessTree(realChild, realExited, { platform: process.platform === "win32" ? "linux" : process.platform });
  assert.equal(realDone, true);
});

test("uninstallWindows passes /l*v to msiexec /x and captures log tail on failure", () => {
  const utf16Log = Buffer.concat([
    Buffer.from([0xff, 0xfe]),
    Buffer.from("Action start 12:00:00: InstallFinalize.\r\nError 1721. Files in use.\r\nAction ended 12:00:01: InstallFinalize. Return value 3.\r\nProperty(S): ProgramFiles64Folder = C:\\Program Files\\\r\n", "utf16le"),
  ]);
  const tmpLog = join(mkdtempSync(join(tmpdir(), "ks-msilog-")), "u.log");
  writeFileSync(tmpLog, utf16Log);
  const parsed = readMsiLogTail(tmpLog);
  assert.match(parsed, /Error 1721\. Files in use/);
  assert.match(parsed, /Return value 3/);
  assert.doesNotMatch(parsed, /Property\(S\)/);
  assert.equal(formatMsiLog("Property(S): OnlyNoise = 1\n"), "Property(S): OnlyNoise = 1");

  let seenLogDir = "";
  const okScripts: string[] = [];
  uninstallWindows("app.msi", "msi", "KS App", {}, (script: string, env: Record<string, string>) => {
    okScripts.push(script);
    if (env.KS_LOG) seenLogDir = dirname(env.KS_LOG);
    return "";
  });
  assert.match(okScripts[0], /'\/x'.*'\/qn'.*'\/norestart'.*'\/l\*v'/);
  assert.ok(seenLogDir && !existsSync(seenLogDir), "cleans up temp log dir on success");

  assert.throws(
    () => uninstallWindows("app.msi", "msi", "KS App", {}, (_script: string, env: Record<string, string>) => {
      if (env.KS_LOG) {
        writeFileSync(env.KS_LOG, Buffer.concat([
          Buffer.from([0xff, 0xfe]),
          Buffer.from("MSI (s) (12:34): MainEngineThread is returning 1603\r\nProperty(S): Noise = 1\r\n", "utf16le"),
        ]));
        const err: any = new Error("ps failed");
        err.stderr = "msiexec ended with 1603";
        throw err;
      }
      return "";
    }),
    (e: Error) => /msiexec ended with 1603/.test(e.message) && /MainEngineThread is returning 1603/.test(e.message) && !/Property\(S\)/.test(e.message),
  );
});

test("a clean exit: an app that ends when asked passes; one that stays or crashes does not", { skip: process.platform === "win32" }, async () => {
  const quit = async (script: string) => {
    const child = spawn(process.execPath, ["-e", `${script}; setInterval(() => {}, 1000); console.log("up")`], { stdio: ["ignore", "pipe", "inherit"] });
    let exit: string | number | null = null;
    const exited = new Promise<void>((done) => child.once("exit", (code, signal) => { exit = signal ?? code; done(); }));
    await new Promise((up) => child.stdout.once("data", up));
    const found = await quitProblems("app", child, exited, () => exit, { platform: "linux", timeoutMs: 500 });
    child.kill("SIGKILL");
    return found.join();
  };
  assert.equal(await quit(""), "", "ended by the signal itself");
  assert.equal(await quit("process.on('SIGTERM', () => process.exit(0))"), "");
  assert.equal(await quit("process.on('SIGTERM', () => process.exit(143))"), "", "a JVM");
  assert.match(await quit("process.on('SIGTERM', () => process.exit(3))"), /ended with an error when asked to quit \(3\)/);
  assert.match(await quit("process.on('SIGTERM', () => {})"), /does not end when asked to/);
  // Windows: its windows are closed, found through the whole process tree; the exit code must be 0.
  const scripts: string[] = [];
  const windows = (code: number | null) => quitProblems("app", { pid: 7 }, Promise.resolve(), () => code, { platform: "win32", ps: (x: string) => { scripts.push(x); return ""; } });
  assert.deepEqual(await windows(0), []);
  assert.match((await windows(143)).join(), /ended with an error/);
  assert.match(scripts[0], /Win32_Process[\s\S]*CloseMainWindow/);
});

test("the clean exit of a tray app", async () => {
  const tray = async (platform: string, ends: string | number | null, on: "ask" | "stop" | "start" | "never" = "stop") => {
    const did: string[] = [];
    let exit: string | number | null = on === "start" ? ends : null;
    let done = () => {};
    const exited = new Promise<void>((d) => { done = d; });
    if (on === "start") done();
    const act = (what: "ask" | "stop") => { did.push(what); if (what === on) { exit = ends; done(); } };
    const found = await quitProblems("app", { pid: 7, kill: () => act("stop") }, exited, () => exit, {
      platform, tray: true, bundleId: "com.example.app", residentMs: 20, timeoutMs: 20,
      ps: (x: string) => { assert.match(x, /Stop-Process -Id/); act("stop"); return ""; }, askToQuit: (id: string) => { assert.equal(id, "com.example.app"); act("ask"); },
    });
    return [did.join(), found.join()];
  };
  assert.deepEqual(await tray("win32", 1), ["stop", ""], "stopped: its exit code does not count");
  assert.match((await tray("win32", 3, "start"))[1], /ended by itself \(3\)/);
  assert.match((await tray("win32", null, "never"))[1], /still there/);
  assert.deepEqual(await tray("darwin", 0, "ask"), ["ask", ""]);
  assert.deepEqual(await tray("darwin", "SIGTERM"), ["ask,stop", ""], "SIGTERM when asking did nothing");
  assert.match((await tray("darwin", 3, "ask"))[1], /ended with an error/);

  const dir = mkdtempSync(join(tmpdir(), "ks-tray-"));
  assert.equal(isTrayApp(dir), false, "no card");
  for (const [card, want] of [['{"tray": true}', true], ['{"name": "x"}', false]] as const) {
    writeFileSync(join(dir, "ks-suite.json"), card);
    assert.equal(isTrayApp(dir), want);
  }
});

test("the self-test gate: the runner's exit code decides, and only a DEV installer is started", async () => {
  const dir = mkdtempSync(join(tmpdir(), "ks-gate-"));
  const runner = join(dir, "runner.mjs"), seen = join(dir, "seen");
  writeFileSync(runner, `import { writeFileSync } from "node:fs"; writeFileSync(${JSON.stringify(seen)}, JSON.stringify(process.argv.slice(2))); process.exit(Number(process.env.KS_TEST_EXIT));`);
  const gate = (code: number) => { process.env.KS_TEST_EXIT = String(code); return selfTestProblems("a.dmg", "/x/app", { app: "ks-app", required: "r.json", timeout: "240", shots: "s" }, runner).join(); };
  try {
    assert.equal(gate(0), "");
    assert.deepEqual(JSON.parse(readFileSync(seen, "utf8")), ["/x/app", "--app", "ks-app", "--required", "r.json", "--timeout", "240", "--shots", "s"]);
    assert.match(gate(1), /no KS_SELFTEST PASS: it failed/);
    assert.match(gate(2), /no KS_SELFTEST PASS/);
    assert.match(gate(124), /timed out/);
    assert.match(gate(9), /ended with 9/);
  } finally {
    delete process.env.KS_TEST_EXIT;
  }
  const o = { dir: folder({ "ks-app-v1.2.0.apk": "x" }), repo: "kumasumit/ks-app", tag: "v1.2.0", version: "1.2.0" };
  await assert.rejects(command("selftest", o), /--app and --required/);
  assert.match((await command("selftest", { ...o, app: "ks-app", required: "r.json" })).join(), /no desktop file to self-test/);

  const appsList = [
    { name: "KS App Server", "file-infix": "server", "mac-module": ":desktop:mac", "windows-module": ":desktop:windows", "bundle-id": "com.ks.app", "self-test": true, "self-test-app": "ks-server", "self-test-required": "server/req.json" },
    { name: "KS App", "file-infix": "", "mac-module": ":desktop:mac:client", "windows-module": ":desktop:windows:client", "bundle-id": "com.ks.app.client" },
  ];
  const files = [
    { f: "ks-app-dev-1.2.0-dev+abc1234-server-macos-arm64.dmg", target: { kind: "dmg", platform: "macos-arm64" } },
    { f: "ks-app-dev-1.2.0-dev+abc1234-macos-arm64.dmg", target: { kind: "dmg", platform: "macos-arm64" } },
  ];
  const picked = selfTestTargets(files, appsList, { app: "ks-app", required: "r.json", only: "macos-arm64" });
  assert.deepEqual(picked.problems, []);
  assert.equal(picked.targets.length, 1);
  assert.equal(picked.targets[0].f, "ks-app-dev-1.2.0-dev+abc1234-server-macos-arm64.dmg");
  assert.equal(picked.targets[0].opts.app, "ks-server");
  assert.equal(picked.targets[0].opts.required, "server/req.json");
  const missingServer = selfTestTargets([files[1]], appsList, { app: "ks-app", required: "r.json", only: "macos-arm64" });
  assert.match(missingServer.problems.join(), /no desktop file to self-test/);
  assert.match((await command("selftest", { dir: folder({ "ks-app-dev-1.2.0-dev+abc1234-macos-arm64.dmg": "x" }), repo: "kumasumit/ks-app", tag: "v1.2.0", version: "1.2.0", only: "macos-arm64", app: "ks-app", required: "r.json", apps: JSON.stringify(appsList) })).join(), /no desktop file to self-test/);
});

test("pre-install/pre-launch guards refuse existing installs, user data, or Uninstall registry entries", () => {
  const root = mkdtempSync(join(tmpdir(), "ks-guard-"));
  const macApps = join(root, "Applications");
  const macSupport = join(root, "Application Support");
  mkdirSync(macApps, { recursive: true });
  mkdirSync(macSupport, { recursive: true });

  // Clean macOS environment allows proceeding.
  assert.deepEqual(findMacConflicts("KS App", { applicationsDir: macApps, appSupportDir: macSupport }), []);
  assert.doesNotThrow(() => assertNoMacConflicts("KS App", { applicationsDir: macApps, appSupportDir: macSupport }));

  // Existing /Applications/<App>.app refuses.
  mkdirSync(join(macApps, "KS App.app"));
  assert.throws(
    () => assertNoMacConflicts("KS App", { applicationsDir: macApps, appSupportDir: macSupport }),
    new RegExp(`Refusing to launch "KS App".*existing app install:.*KS App\\.app`),
  );

  // Existing ~/Library/Application Support/<App> refuses.
  const macAppsClean = join(root, "Applications-clean");
  mkdirSync(macAppsClean);
  mkdirSync(join(macSupport, "KS App"));
  assert.throws(
    () => assertNoMacConflicts("KS App", { applicationsDir: macAppsClean, appSupportDir: macSupport }),
    /Refusing to launch "KS App".*existing user app data:.*KS App/,
  );

  // Clean Windows environment allows proceeding.
  const winPf = join(root, "ProgramFiles");
  const winLocal = join(root, "LocalAppData");
  const winApp = join(root, "AppData");
  mkdirSync(winPf);
  mkdirSync(winLocal);
  mkdirSync(winApp);
  const noReg = () => "null";
  assert.deepEqual(findWindowsConflicts("KS App", { programFiles: winPf, localAppData: winLocal, appData: winApp, checkRegistry: true, ps: noReg }), []);
  assert.doesNotThrow(() => assertNoWindowsConflicts("KS App", { programFiles: winPf, localAppData: winLocal, appData: winApp, checkRegistry: true, ps: noReg }));

  // Existing ProgramFiles install dir refuses.
  mkdirSync(join(winPf, "KS App"));
  assert.throws(
    () => assertNoWindowsConflicts("KS App", { programFiles: winPf, localAppData: winLocal, appData: winApp, checkRegistry: true, ps: noReg }),
    /Refusing to install\/launch "KS App".*existing install dir:.*KS App/,
  );

  // Existing %APPDATA% dir refuses.
  const winPfClean = join(root, "ProgramFiles-clean");
  mkdirSync(winPfClean);
  mkdirSync(join(winApp, "KS App"));
  assert.throws(
    () => assertNoWindowsConflicts("KS App", { programFiles: winPfClean, localAppData: winLocal, appData: winApp, checkRegistry: true, ps: noReg }),
    /Refusing to install\/launch "KS App".*existing user app data:.*KS App/,
  );

  // Existing %LOCALAPPDATA% dir refuses.
  const winAppClean = join(root, "AppData-clean");
  mkdirSync(winAppClean);
  mkdirSync(join(winLocal, "KS App"));
  assert.throws(
    () => assertNoWindowsConflicts("KS App", { programFiles: winPfClean, localAppData: winLocal, appData: winAppClean, checkRegistry: true, ps: noReg }),
    /Refusing to install\/launch "KS App".*existing install\/data dir:.*KS App/,
  );

  // Existing Uninstall registry entry refuses even with no directories on disk.
  const winLocalClean = join(root, "LocalAppData-clean");
  mkdirSync(winLocalClean);
  assert.throws(
    () => assertNoWindowsConflicts("KS App", {
      programFiles: winPfClean,
      localAppData: winLocalClean,
      appData: winAppClean,
      checkRegistry: true,
      ps: () => JSON.stringify({ DisplayName: "KS App", InstallLocation: "C:\\Program Files\\KS App" }),
    }),
    /Refusing to install\/launch "KS App".*existing Windows Uninstall registry entry for "KS App".*C:\\Program Files\\KS App/,
  );
});

test("release workflows clear shared compiler and native cache env vars", () => {
  for (const name of ["tauri-app-release-publish.yml", "kotlin-app-release.yml"]) {
    const wf = readFileSync(new URL(`../../.github/workflows/${name}`, import.meta.url), "utf8");
    assert.match(wf, /RUSTC_WRAPPER: ""/, name);
    assert.match(wf, /SCCACHE_DIR: ""/, name);
    assert.match(wf, /STREAMFLIX_FFMPEG_CACHE: ""/, name);
  }
});

// issue: KU-084
test("the checks after publishing are rehearsed on the draft, and a missing --dir is said by name", { skip: process.platform === "win32" }, async () => {
  const dir = folder({ "ks-app-v1.2.0.apk": "new" });
  const draft = { ...release("ks-rehearsal-7", ["ks-app-v1.2.0.apk"]), draft: true };
  writeFileSync(join(dir, "meta", "release.json"), JSON.stringify(draft));
  writeFileSync(join(dir, "meta", "releases.json"), JSON.stringify([release("v1.1.0", files("1.1.0"))]));
  const bin = mkdtempSync(join(tmpdir(), "ks-gh-")), log = join(bin, "log");
  writeFileSync(join(bin, "gh"), `#!/bin/sh\necho "$*" >> "${log}"\ncase "$*" in *releases/tags/*) echo '{"draft":false,"prerelease":false}';; *) echo '{"tag_name":"v1.2.0"}';; esac\n`, { mode: 0o755 });
  writeFileSync(log, "");
  const o = { repo: "kumasumit/ks-app", tag: "v1.2.0", version: "1.2.0" };
  const path = process.env.PATH;
  process.env.PATH = `${bin}:${path}`;
  try {
    assert.deepEqual(await command("published", { ...o, dir, rehearse: true }), []);
    assert.deepEqual(await command("baseline", { ...o, dir, rehearse: true }), []);
    assert.equal(readFileSync(log, "utf8"), "", "GitHub is neither changed nor asked");
    const record = JSON.parse(readFileSync(join(dir, "meta", "download-baseline.json"), "utf8"));
    assert.deepEqual([record.tag, record.earlier.length], ["v1.2.0", 1]);
    writeFileSync(join(dir, "meta", "release.json"), JSON.stringify({ ...draft, prerelease: true }));
    assert.match((await command("published", { ...o, dir, rehearse: true })).join(), /pre-release/);
    // A platform's tag must not become the latest: the real latest is asked for.
    writeFileSync(join(dir, "meta", "release.json"), JSON.stringify(draft));
    assert.deepEqual(await command("published", { ...o, tag: "mac-v1.2.0", dir, rehearse: true }), []);
    assert.match(readFileSync(log, "utf8"), /^api repos\/kumasumit\/ks-app\/releases\/latest\n$/);
    // The real check needs no folder: the own build's publish step called it without one and stopped there.
    assert.deepEqual(await command("published", o), []);
  } finally {
    process.env.PATH = path;
  }
  await assert.rejects(command("baseline", o), /--dir .* is missing/);
  await assert.rejects(command("files", { ...o, dir, rehearse: true }), /--rehearse is for/);
});

test("the updater is read from a copy when the tools are inside node_modules", async () => {
  const src = fileURLToPath(new URL("../src", import.meta.url));
  assert.match(importable(src), /typescript\/src\/appUpdate\.ts$/);
  const home = mkdtempSync(join(tmpdir(), "ks-app-"));
  const inside = join(home, "node_modules", "ks-utility", "typescript", "src");
  cpSync(src, inside, { recursive: true });
  const address = importable(inside);
  assert.doesNotMatch(address, /node_modules/);
  assert.equal(typeof (await import(address)).isNewerVersion, "function");
});

test("a draft from our own computers may hold the digest of its sums, and only the right one", () => {
  const sums = `${hex("ks-app-v1.2.0.apk")}  ks-app-v1.2.0.apk\n`;
  const draft = (digest: string) => { const r = release("v1.2.0", ["ks-app-v1.2.0.apk"]); r.assets.push({ name: "SHA256SUMS", digest: `sha256:${hex(sums)}` } as any, { name: "files-sha256", digest: `sha256:${digest}` } as any); return r; };
  assert.deepEqual(assetProblems(draft(hex(`${hex(sums)}\n`)), sums), []);
  assert.match(assetProblems(draft(hex("other")), sums).join(), /files-sha256 in the release is not the verified file/);
});

// issue: KU-087
test("a Mac program that cannot load the app's own libraries is refused (Griha Hub 1.14.1)", () => {
  const signature = (flags: string, team: string) => `Identifier=ffprobe\nCodeDirectory v=20500 size=776 flags=${flags} hashes=14+7 location=embedded\nTeamIdentifier=${team}\n`;
  const allowed = '<plist version="1.0"><dict><key>com.apple.security.cs.disable-library-validation</key><true/></dict></plist>';
  const helper = { name: "ffprobe", links: ["@rpath/libavutil.61.dylib", "/usr/lib/libSystem.B.dylib"], signature: signature("0x10000(runtime)", "not set"), entitlements: "", executable: true };
  assert.match(programProblems(helper).join(), /ffprobe loads the app's own @rpath\/libavutil.*does not start/);
  for (const own of ["@loader_path/../lib/a.dylib", "@executable_path/a.dylib"]) assert.equal(programProblems({ ...helper, links: [own] }).length, 1, own);
  assert.equal(programProblems({ ...helper, signature: signature("0x10002(adhoc,runtime)", "not set") }).length, 1);
  // Each of these starts: the entitlement, a Team ID, no hardened runtime, only the system's libraries.
  assert.deepEqual(programProblems({ ...helper, entitlements: allowed }), []);
  assert.equal(programProblems({ ...helper, entitlements: allowed.replace("<true/>", "<false/>") }).length, 1);
  assert.deepEqual(programProblems({ ...helper, signature: signature("0x10000(runtime)", "JCDTMS22B4") }), []);
  assert.deepEqual(programProblems({ ...helper, signature: signature("0x20002(adhoc,linker-signed)", "not set") }), []);
  assert.deepEqual(programProblems({ ...helper, links: ["/usr/lib/libSystem.B.dylib"] }), []);
  assert.match(programProblems({ ...helper, entitlements: allowed, executable: false }).join(), /without the execute bit/);
});

test("a real Mac app with the fault of 1.14.1 is refused, and passes once signed right", { skip: process.platform !== "darwin" }, () => {
  const app = join(mkdtempSync(join(tmpdir(), "ks-app-")), "KS Test.app");
  const dir = join(app, "Contents", "app");
  mkdirSync(dir, { recursive: true });
  const sh = (command: string, ...args: string[]) => { const r = spawnSync(command, args, { cwd: dir, encoding: "utf8" }); assert.equal(r.status, 0, r.stderr); };
  writeFileSync(join(dir, "own.c"), "int own(void) { return 0; }\n");
  writeFileSync(join(dir, "helper.c"), "int own(void);\nint main(void) { return own(); }\n");
  writeFileSync(join(dir, "allowed.plist"), '<?xml version="1.0" encoding="UTF-8"?><plist version="1.0"><dict><key>com.apple.security.cs.disable-library-validation</key><true/></dict></plist>');
  sh("clang", "-arch", "arm64", "-dynamiclib", "-install_name", "@rpath/libown.dylib", "-o", "libown.dylib", "own.c");
  sh("clang", "-arch", "arm64", "-Wl,-rpath,@executable_path", "-o", "helper", "helper.c", "libown.dylib");
  const sign = (file: string, ...more: string[]) => sh("codesign", "--force", "--options", "runtime", "--timestamp=none", "--sign", "-", ...more, file);
  const starts = () => spawnSync(join(dir, "helper"), { encoding: "utf8" }).status === 0;
  sign("libown.dylib");
  sign("helper");
  assert.equal(starts(), false, "macOS itself refuses it");
  assert.match(macProgramProblems(app).join(), /^Contents\/app\/helper loads the app's own @rpath\/libown\.dylib/);
  sign("helper", "--entitlements", "allowed.plist");
  assert.equal(starts(), true);
  assert.deepEqual(macProgramProblems(app), []);
  chmodSync(join(dir, "helper"), 0o644);
  assert.match(macProgramProblems(app).join(), /without the execute bit/);
});
