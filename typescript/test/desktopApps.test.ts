// Several desktop apps in one release (typescript/tools/desktop-apps.mjs, the multi-app parts of
// release-verify.mjs, forDesktopApp, and the release workflow's scripts for them).
import { test } from "node:test";
import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { createHash } from "node:crypto";
import { mkdirSync, mkdtempSync, readFileSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import * as updater from "../src/appUpdate.ts";
// @ts-ignore: a plain JavaScript module
import { appRelease, infixOf, parseApps } from "../tools/desktop-apps.mjs";
// @ts-ignore: a plain JavaScript module
import { appIdentityProblems, command, formerCopyProblems, identityProblems, previousRelease, updaterProblems } from "../tools/release-verify.mjs";
import { fileURLToPath } from "node:url";

const server = { name: "KS App Server", "file-infix": "server", "mac-module": ":desktop:mac", "windows-module": ":desktop:windows", "bundle-id": "com.ks.app", former: true, "renamed-from": "KS App" };
const client = { name: "KS App", "mac-module": ":desktop:mac:client", "windows-module": ":desktop:windows:client", "bundle-id": "com.ks.app.client" };
const input = JSON.stringify([server, client]);
const apps = parseApps(input);
/** As the workflow passes it on: checked, with every file-infix written out. */
const checked = JSON.stringify(apps);
const repo = { owner: "kumasumit", name: "ks-app" };
const hex = (s: string) => createHash("sha256").update(s).digest("hex");
const release = (tag: string, sized: Record<string, number>) => ({
  tag_name: tag, draft: false, prerelease: false,
  assets: Object.entries(sized).map(([name, size]) => ({ name, size, digest: `sha256:${hex(name)}`, browser_download_url: `https://github.com/kumasumit/ks-app/releases/download/${tag}/${name}` })),
});
const old = release("v1.0.0", { "ks-app-v1.0.0-macos-arm64.dmg": 90, "ks-app-v1.0.0.apk": 5 });
const both = release("v2.0.0", { "ks-app-v2.0.0-macos-arm64.dmg": 80, "ks-app-v2.0.0-server-macos-arm64.dmg": 95, "ks-app-v2.0.0.apk": 5 });
const names = (r: { assets: { name: string }[] }) => r.assets.map((a) => a.name);
const dmg = { kind: "dmg", platform: "macos-arm64" };

test("desktop-apps is checked, with every reason it is wrong", () => {
  assert.equal(apps.length, 2);
  assert.equal(apps[1]["file-infix"], "");
  const bad = (list: unknown, why: RegExp) => assert.throws(() => parseApps(typeof list === "string" ? list : JSON.stringify(list)), why);
  bad("nonsense", /not valid JSON/);
  bad([server], /two or more/);
  bad([server, { ...client, "file-infix": "server" }], /two apps have the file-infix/);
  bad([server, { ...client, "file-infix": "macos" }], /name no platform/);
  bad([server, { ...client, "file-infix": "tv-app" }], /name no platform/);
  bad([server, { ...client, "bundle-id": "com.ks.app.client.dev" }], /production ID/);
  bad([server, { ...client, "bundle-id": undefined }], /needs its bundle-id/);
  bad([server, { ...client, "bundle-id": "com.ks.app" }], /two apps have the bundle-id/);
  bad([server, { ...client, "mac-module": ":desktop:mac" }], /two apps have the mac-module/);
  bad([server, { ...client, "mac-module": "desktop/mac" }], /not a Gradle module path/);
  bad([server, { ...client, name: "KS App DEV" }], /adds " DEV" itself/);
  bad([server, { ...client, former: true }], /only one app can be "former"/);
  bad([server, { ...client, "renamed-from": "X" }], /belongs to the former app/);
  for (const invalid of ["", "  ", "KS App, ", ", KS App", "KS App | Old", "KS App\nOld", "KS App DEV", "Old Debug"]) {
    bad([{ ...server, "renamed-from": invalid }, client], /renamed-from/);
  }
  const multiRenamed = parseApps(JSON.stringify([{ ...server, "renamed-from": "KS App, Legacy App" }, client]));
  assert.equal(multiRenamed[0]["renamed-from"], "KS App, Legacy App");
  bad([server, { ...client, "self-test": "yes" }], /"self-test" is true or false/);
  bad([server, { ...client, "self-test-app": "ks-client" }], /belongs to a self-tested app/);
  bad([server, { ...client, "self-test-required": "req.json" }], /belongs to a self-tested app/);
  bad([server, { ...client, "self-test": true, "self-test-app": "KS_App" }], /self-test-app/);
  bad([server, { ...client, "self-test": true, "self-test-required": " " }], /self-test-required cannot be empty/);
  const withSelfTest = parseApps(JSON.stringify([{ ...server, "self-test": true, "self-test-app": "ks-app-server", "self-test-required": "server/req.json" }, client]));
  assert.equal(withSelfTest[0]["self-test"], true);
  // Own-build multi-app entries may specify boolean mac/windows flags instead of Gradle module paths.
  const ownMulti = parseApps(JSON.stringify([
    { name: "KS App Server", "file-infix": "server", mac: true, windows: true, "bundle-id": "com.ks.app", former: true },
    { name: "KS App Client", mac: true, windows: true, "bundle-id": "com.ks.app.client" },
  ]));
  assert.equal(ownMulti.length, 2);
  bad([{ name: "KS App Server", "file-infix": "server", mac: true }, client], /needs its bundle-id/);
  bad([{ name: "KS App Server", "file-infix": "server", mac: "yes", "bundle-id": "com.ks.app" }, client], /"mac" is true or false/);
  bad([{ name: "KS App Server", "file-infix": "server" }, client], /no mac-module and no windows-module/);
  bad([server, { ...client, stem: "x" }], /unknown field "stem"/);
  const cli = spawnSync(process.execPath, [fileURLToPath(new URL("../tools/desktop-apps.mjs", import.meta.url)), input], { encoding: "utf8" });
  assert.equal(cli.status, 0, cli.stderr);
  assert.equal(cli.stdout.trim().split("\n").length, 1);
});

test("each desktop file belongs to one app; a release from before has the former app's", () => {
  assert.equal(infixOf("ks-app-v2.0.0-server-windows-x64.msi", apps), "server");
  assert.equal(infixOf("ks-app-dev-2.0.0-dev+abc1234-server-macos-arm64.dmg", apps), "server");
  assert.equal(infixOf("ks-app-v2.0.0-macos-arm64.dmg", apps), "");
  assert.deepEqual(names(appRelease(both, apps, apps[0])), ["ks-app-v2.0.0-server-macos-arm64.dmg", "ks-app-v2.0.0.apk"]);
  assert.deepEqual(names(appRelease(both, apps, apps[1])), ["ks-app-v2.0.0-macos-arm64.dmg", "ks-app-v2.0.0.apk"]);
  assert.deepEqual(names(appRelease(old, apps, apps[0])), ["ks-app-v1.0.0-macos-arm64.dmg", "ks-app-v1.0.0.apk"]);
  assert.deepEqual(names(appRelease(old, apps, apps[1])), ["ks-app-v1.0.0.apk"]);
});

test("each app's previous release is its own; the new app's first release has none", () => {
  const of = (i: number, version: string, list = [both, old]) => previousRelease(list, version, dmg, updater, (r: any) => appRelease(r, apps, apps[i]));
  assert.equal(of(0, "2.0.0").asset, "ks-app-v1.0.0-macos-arm64.dmg");
  assert.equal(of(1, "2.0.0"), null);
  assert.equal(of(0, "2.1.0").asset, "ks-app-v2.0.0-server-macos-arm64.dmg");
  assert.equal(of(1, "2.1.0").asset, "ks-app-v2.0.0-macos-arm64.dmg");
});

test("each app's updater takes only its own file", () => {
  for (const [i, file] of [[0, "ks-app-v2.0.0-server-macos-arm64.dmg"], [1, "ks-app-v2.0.0-macos-arm64.dmg"]] as const) {
    const own = (r: any) => appRelease(r, apps, apps[i]);
    assert.deepEqual(updaterProblems(updater, own(both), [old].map(own), repo, dmg, file, "2.0.0", "1.0.0", "this updater"), []);
    // The updater's own helper takes the same files.
    const parsed = updater.parseRelease(both, repo)!;
    assert.deepEqual(updater.forDesktopApp(parsed, apps[i]["file-infix"]).assets.map((a) => a.name), [file]);
  }
  const platformTag = updater.parseReleases([release("mac-v2.0.0", { "ks-app-v2.0.0-server-macos-arm64.dmg": 1 })], repo, "macos-arm64")!;
  assert.equal(updater.forDesktopApp(platformTag, "server").assets.length, 1);
  assert.equal(updater.forDesktopApp(platformTag, "").assets.length, 0);
});

test("older installed copies take the larger file: it must be the former app's, or they must know better", () => {
  const file = "ks-app-v2.0.0-server-macos-arm64.dmg";
  assert.deepEqual(formerCopyProblems(updater, both, [old], repo, dmg, file, apps[0]), []);
  const smaller = release("v2.0.0", { "ks-app-v2.0.0-macos-arm64.dmg": 99, [file]: 95 });
  assert.match(formerCopyProblems(updater, smaller, [old], repo, dmg, file, apps[0]).join(), /would pick ks-app-v2\.0\.0-macos-arm64\.dmg/);
  assert.deepEqual(formerCopyProblems(updater, smaller, [old], repo, dmg, file, { ...apps[0], "own-files-since": "v1.0.0" }), []);
  assert.match(formerCopyProblems(updater, smaller, [old], repo, dmg, file, { ...apps[0], "own-files-since": "v1.5.0" }).join(), /not a published release/);
});

test("each file carries its app's name and bundle ID; only the stated rename passes", () => {
  const now = { id: "com.ks.app", name: "KS App Server", bundle: "KS App Server" };
  assert.deepEqual(appIdentityProblems("f.dmg", "dmg", now, apps[0]), []);
  assert.match(appIdentityProblems("f.dmg", "dmg", now, apps[1]).join(), /called "KS App Server".*bundle ID is com\.ks\.app, not com\.ks\.app\.client/);
  assert.deepEqual(appIdentityProblems("f.dmg", "dmg", { id: "com.ks.app.client.dev", bundle: "KS App DEV" }, apps[1], true), []);
  assert.deepEqual(appIdentityProblems("f.msi", "msi", { name: "KS App" }, apps[1]), []);
  const before = { id: "com.ks.app", name: "KS App" };
  assert.deepEqual(identityProblems("f.dmg", now, before, "KS App"), []);
  assert.deepEqual(identityProblems("f.dmg", now, { id: "com.ks.app", name: "Legacy App" }, "KS App, Legacy App"), []);
  assert.match(identityProblems("f.dmg", now, before).join(), /production identities never change/);
  assert.match(identityProblems("f.dmg", { ...now, id: "com.ks.other" }, before, "KS App").join(), /the ID is com\.ks\.other/);
});

test("the updater command asks for each app by itself", async () => {
  const dir = mkdtempSync(join(tmpdir(), "ks-apps-test-"));
  mkdirSync(join(dir, "files"));
  mkdirSync(join(dir, "meta"));
  const files = { "ks-app-v2.0.0-macos-arm64.dmg": "c", "ks-app-v2.0.0-server-macos-arm64.dmg": "server" };
  for (const [n, t] of Object.entries(files)) writeFileSync(join(dir, "files", n), t);
  writeFileSync(join(dir, "meta", "releases.json"), JSON.stringify([old]));
  const log = console.log;
  console.log = () => {};
  try {
    const o = { dir, repo: "kumasumit/ks-app", tag: "v2.0.0", version: "2.0.0" };
    assert.deepEqual(await command("updater", { ...o, apps: input }), []);
    assert.notDeepEqual(await command("updater", o), [], "without the apps list the two files are one product");
  } finally {
    console.log = log;
  }
});

const workflow = readFileSync(new URL("../../.github/workflows/kotlin-app-release.yml", import.meta.url), "utf8");
/** The bash between two markers of the workflow, without its indentation. */
const block = (name: string) => workflow.slice(workflow.indexOf(`# ${name} script: begin`), workflow.indexOf(`# ${name} script: end`));
const hasJq = spawnSync("jq", ["--version"]).status === 0;
const bash = (script: string, env: Record<string, string>, cwd?: string) => spawnSync("bash", ["-eo", "pipefail", "-c", script], { cwd, encoding: "utf8", env: { PATH: process.env.PATH, ...env } });
const one = JSON.stringify([{ name: "KS App", "file-infix": "", "mac-module": ":desktop:mac", "windows-module": "" }]);

test("the workflow collects each app's dmg under its own name", { skip: !hasJq }, () => {
  const dir = mkdtempSync(join(tmpdir(), "ks-collect-"));
  for (const [m, n] of [["desktop/mac", "S.dmg"], ["desktop/mac/client", "C.dmg"]]) {
    const f = join(dir, m, "build/compose/binaries/main-release/dmg", n);
    mkdirSync(dirname(f), { recursive: true });
    writeFileSync(f, n);
  }
  const env = { BASE: "ks-app-v2.0.0", TAIL: "macos-arm64.dmg" };
  const r = bash(block("desktop-collect"), { ...env, APPS: checked }, dir);
  assert.equal(r.status, 0, r.stderr + r.stdout);
  assert.equal(readFileSync(join(dir, "dist/ks-app-v2.0.0-server-macos-arm64.dmg"), "utf8"), "S.dmg");
  assert.equal(readFileSync(join(dir, "dist/ks-app-v2.0.0-macos-arm64.dmg"), "utf8"), "C.dmg");
  assert.equal(bash(block("desktop-collect"), { ...env, APPS: one }, dir).status, 0);
});

// issue: KU-008
test("the Windows build makes the app image the version check reads", () => {
  assert.match(workflow, /tasks\+=\("\$module:createReleaseDistributable" "\$module:packageReleaseMsi"\)/);
  assert.match(workflow, /image="\$\(echo "\$\{module#:\}" \| tr ':' '\/'\)\/build\/compose\/binaries\/main-release\/app"/);
});

test("the draft holds exactly each app's files, and the notes name them", { skip: !hasJq }, () => {
  const dir = mkdtempSync(join(tmpdir(), "ks-expected-"));
  mkdirSync(join(dir, "dist"));
  const env = { BASE: "ks-app-v2.0.0", APK_BASE: "ks-app-v2.0.0", PHONE: "false", TV: "false", MAC: "true", WINDOWS: "true", APPS: checked };
  const all = ["-macos-arm64.dmg", "-windows-x64.msi", "-server-macos-arm64.dmg", "-server-windows-x64.msi"].map((t) => `ks-app-v2.0.0${t}`);
  for (const f of all.slice(1)) writeFileSync(join(dir, "dist", f), f);
  assert.notEqual(bash(block("release-expected"), env, dir).status, 0, "a missing app file");
  writeFileSync(join(dir, "dist", all[0]), "x");
  const r = bash(block("release-expected"), env, dir);
  assert.equal(r.status, 0, r.stderr + r.stdout);
  // Android: APKs only, unless the app asks for the AAB too (build-aab).
  const android = { ...env, PHONE: "true", TV: "true" };
  for (const f of ["ks-app-v2.0.0.apk", "ks-app-v2.0.0-google-tv.apk"]) writeFileSync(join(dir, "dist", f), f);
  assert.equal(bash(block("release-expected"), { ...android, BUILD_AAB: "false" }, dir).status, 0);
  assert.notEqual(bash(block("release-expected"), { ...android, BUILD_AAB: "true" }, dir).status, 0, "the AABs are missing");
  for (const f of ["ks-app-v2.0.0.aab", "ks-app-v2.0.0-google-tv.aab"]) writeFileSync(join(dir, "dist", f), f);
  assert.equal(bash(block("release-expected"), { ...android, BUILD_AAB: "true" }, dir).status, 0);
  assert.notEqual(bash(block("release-expected"), { ...android, BUILD_AAB: "false" }, dir).status, 0, "an AAB that was not asked for");
  const notes = bash(block("release-apps"), { ...env, WINDOWS: "false" }).stdout;
  assert.equal(notes, "- KS App Server: `ks-app-v2.0.0-server-macos-arm64.dmg`\n- KS App: `ks-app-v2.0.0-macos-arm64.dmg`\n");
  const beta = bash(block("release-beta"), { BETA: "windows", PLATFORM: "all", MAC: "true", WINDOWS: "true", ANDROID: "false", APPS: checked });
  assert.equal(beta.status, 0, beta.stderr);
  assert.deepEqual(beta.stdout.match(/\*\*Windows: Beta\*\* \([^)]*\)/g), ["**Windows: Beta** (KS App Server)", "**Windows: Beta** (KS App)"]);
});

test("gradle-properties become -P words; the workflow's own, signing and secrets are refused", () => {
  const dir = mkdtempSync(join(tmpdir(), "ks-props-"));
  const out = join(dir, "out");
  const run = (PROPERTIES: string, PROD = "false") => {
    writeFileSync(out, "");
    const r = bash(block("gradle-properties"), { PROPERTIES, PROD, GITHUB_OUTPUT: out }, dir);
    return { status: r.status, log: r.stdout, args: readFileSync(out, "utf8") };
  };
  assert.equal(run("").args, "args=\n");
  assert.equal(run("streamflix.trains=A\r\n  app.flag=x,y empty=\n").args, "args=-Pstreamflix.trains=A -Papp.flag=x,y -Pempty=\n");
  // A release and a production rehearsal take none.
  assert.equal(run(" \n ", "true").status, 0);
  assert.notEqual(run("streamflix.trains=A", "true").status, 0);
  assert.notEqual(run("streamflix.trains=A", "").status, 0, "anything but a DEV build");
  for (const bad of ["noequals", "a=$(id)", "a=*", "a='b'", "versionName=1", "ksVariant=prod", "org.gradle.dependency.verification=off", "systemProp.x=1", "android.injected.signing.store.file=x", "compose.desktop.mac.sign=false", "signing.keyId=1", "tmdb.apiKey=1", "MY_TOKEN=1"]) assert.notEqual(run(bad).status, 0, bad);
});

test("every Gradle call of the release workflow gets the checked properties", () => {
  const calls = workflow.match(/\.\/gradlew (?:[^\n]*\\\n)*[^\n]*/g)!;
  assert.equal(calls.length, 13);
  for (const c of calls) assert.match(c, /\$KS_PROPS/);
  assert.equal(workflow.match(/KS_PROPS: \$\{\{ needs\.version\.outputs\.gradle_args \}\}/g)!.length, 13);
});

test("a DEV build may choose several platforms; a release and a production rehearsal may not", () => {
  const script = `${block("platforms")}\necho "$(want m android) $(want m google-tv) $(want m mac) $(want "" windows)"`;
  const run = (env: Record<string, string>) => bash(script, { release: "false", platform: "all", REHEARSE_PLATFORMS: "", PRODUCTION_COMMIT: "", ...env });
  assert.match(run({}).stdout, /^true true true false$/m);
  assert.match(run({ platform: "mac" }).stdout, /^false false true false$/m);
  assert.match(run({ REHEARSE_PLATFORMS: "mac android" }).stdout, /^true false true false$/m);
  assert.match(run({ REHEARSE_PLATFORMS: "mac", release: "true" }).stdout, /^true true true false$/m);
  for (const bad of [{ REHEARSE_PLATFORMS: "linux" }, { REHEARSE_PLATFORMS: "mac", PRODUCTION_COMMIT: "abc" }, { REHEARSE_PLATFORMS: "mac", platform: "windows" }]) assert.notEqual(run(bad).status, 0);
});

test("the TMDB key reaches only the build steps, never a pull request, a script or a cache", () => {
  const steps = workflow.split(/^(?=      - )/m).filter((s) => s.includes("secrets.TMDB_API_KEY"));
  assert.deepEqual(steps.map((s) => /name: (.*)/.exec(s)![1]), ["Build release APK", "Build the AAB (DEV)", "Build the dmg", "Build the msi"]);
  for (const s of steps) {
    assert.match(s, /TMDB_API_KEY: \$\{\{ \(github\.event_name == 'push' \|\| github\.event_name == 'workflow_dispatch'\) && secrets\.TMDB_API_KEY \|\| '' \}\}/);
    assert.match(s, /\$\{TMDB_API_KEY:\+--no-build-cache --no-configuration-cache\}/);
  }
  assert.equal(workflow.match(/secrets\.TMDB_API_KEY/g)!.length, 4);
  // The only use of the value in a script is the test of whether there is one.
  assert.doesNotMatch(workflow.replace(/\$\{TMDB_API_KEY:\+[^}]*\}/g, ""), /\$\{?TMDB_API_KEY/);
});

test("an empty desktop-apps beside the module inputs builds the one app", { skip: !hasJq }, () => {
  const step = workflow.split(/^(?=      - )/m).find((s) => s.startsWith("      - name: Desktop apps\n"))!;
  const script = step.slice(step.indexOf("run: |\n") + 7).split("\n").filter((l) => l.startsWith("          ")).map((l) => l.slice(10)).join("\n");
  const out = join(mkdtempSync(join(tmpdir(), "ks-one-")), "out");
  writeFileSync(out, "");
  const r = bash(script, { DESKTOP_APPS: "", NAME: "KS App", MAC_MODULE: ":desktop:mac", WINDOWS_MODULE: "", GITHUB_OUTPUT: out });
  assert.equal(r.status, 0, r.stderr);
  const text = readFileSync(out, "utf8");
  assert.doesNotMatch(text, /^apps=/m);
  assert.deepEqual(JSON.parse(/^modules=(.*)$/m.exec(text)![1]), [{ name: "KS App", "file-infix": "", "mac-module": ":desktop:mac", "windows-module": "" }]);
});

test("every script of the release workflow is valid bash", () => {
  const lines = workflow.split("\n");
  let checked = 0;
  for (let i = 0; i < lines.length; i++) {
    const m = /^(\s*)run: (\|)?\s*(.*)$/.exec(lines[i]);
    if (!m) continue;
    let script = m[3];
    if (m[2]) {
      const body: string[] = [];
      while (i + 1 < lines.length && (lines[i + 1] === "" || lines[i + 1].startsWith(`${m[1]}  `))) body.push(lines[++i].slice(m[1].length + 2));
      script = body.join("\n");
    }
    const r = spawnSync("bash", ["-n"], { input: script.replace(/\$\{\{.*?\}\}/g, "x"), encoding: "utf8" });
    assert.equal(r.status, 0, `line ${i}: ${r.stderr}`);
    checked++;
  }
  assert.ok(checked > 40);
});
