// own-release-publish.yml: the publish half of a release built on our own computers (specs/own-build.md).
import { test } from "node:test";
import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { createHash } from "node:crypto";
import { chmodSync, existsSync, mkdirSync, mkdtempSync, readdirSync, readFileSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { fileURLToPath } from "node:url";
// @ts-ignore: a plain JavaScript module
import { attachSignature, evaluateReleaseFilesStatus, fetchDraft, publishDraft, tagProblem, uploadDraftRelease, writeChecksums } from "../tools/release-files.mjs";
// @ts-ignore: a plain JavaScript module
import { command } from "../tools/release-verify.mjs";

const read = (name: string) => readFileSync(new URL(`../../.github/workflows/${name}`, import.meta.url), "utf8");
const text = read("own-release-publish.yml");
const jobs = new Map(text.split("\njobs:\n")[1].split(/\n(?=  [\w-]+:\n)/).map((p) => [/^\s*(?:#.*\n\s*)*([\w-]+):/.exec(p)![1], p] as [string, string]));
const script = (from: string, name: string) => from.slice(from.indexOf(`# ${name} script: begin`), from.indexOf(`# ${name} script: end`));
const shell = { skip: process.platform === "win32" };

test("who may do what: one job publishes, a rehearsal and a pull request never do", () => {
  assert.deepEqual([...jobs.keys()], ["rehearse", "verify-draft", "verify-windows", "publish"]);
  for (const [name, job] of jobs) {
    assert.equal(/environment: production/.test(job), name === "publish", name);
    assert.equal(/secrets\.KS_UPDATE_KEY/.test(job), name === "publish", name);
    assert.equal(/attach-signature|publish-draft/.test(job), name === "publish", name);
    assert.doesNotMatch(job, /gh release /, "gh finds a draft by the tag's name, and several drafts can have it");
    assert.equal(/contents: write/.test(job), ["publish", "verify-draft"].includes(name), name);
    // Which tools: those of this very workflow, in every job.
    assert.match(job, /ref: \$\{\{ job\.workflow_sha \|\| 'release' \}\}/, name);
    for (const step of job.split("\n      - ").filter((s) => /secrets\.KS_UPDATE_KEY/.test(s))) assert.doesNotMatch(step, /GH_TOKEN|github\.token|upload/, "the key's step only signs");
    for (const step of job.split("\n      - ").filter((s) => /-c "\$(NOTES|TEST)"/.test(s))) assert.doesNotMatch(step, /GH_TOKEN|secrets\./, "the app's own commands see no token");
  }
  for (const name of ["verify-draft", "publish"]) assert.match(jobs.get(name)!, /!inputs\.rehearsal\s+&& github\.event_name == 'push' && github\.ref_type == 'tag'/, name);
  assert.match(jobs.get("rehearse")!, /if: inputs\.rehearsal && github\.event_name != 'pull_request'/);
  assert.match(jobs.get("rehearse")!, /rehearse --at-github[\s\S]*tell-site\.mjs --check/);
  assert.doesNotMatch(jobs.get("publish")!, /-c "\$NOTES"|own-release-files/, "publish runs no code of the app and downloads no package");
});

test("publishing: unchanged, sign, attach, publish, check, count, and the site whenever it is public", () => {
  const publish = jobs.get("publish")!, order = ["mjs unchanged", "update-sign.mjs sign", "mjs attach-signature", "mjs publish-draft", "mjs published --assets --dir release", "mjs baseline", "id: public", "tell-site.mjs"].map((s) => publish.indexOf(s));
  assert.ok(order.every((n, i) => n > 0 && (i === 0 || n > order[i - 1])), order.join());
  assert.match(publish, /publish-draft [^\n]*--sha "\$GITHUB_SHA"/, "the commit whose files were checked");
  assert.equal(script(text, "public"), script(read("tauri-app-release-publish.yml"), "public"));
  assert.match(publish.trimEnd(), /- name: Tell the site\n        if: always\(\) && steps\.public\.outputs\.yes == 'true'\n        env:\n          GH_TOKEN: \$\{\{ secrets\.KS_SITE_DISPATCH_TOKEN \}\}\n        run: node ks-core\/typescript\/tools\/tell-site\.mjs$/);
});

/** Runs a script of the workflow with a stand-in for gh. */
function run(name: string, dir: string, env: Record<string, string>, gh = "") {
  const bin = mkdtempSync(join(tmpdir(), "ks-gh-"));
  writeFileSync(join(bin, "gh"), `#!/bin/bash\necho "$*" >> "${bin}/log"\n${gh}\n`);
  chmodSync(join(bin, "gh"), 0o755);
  const r = spawnSync("bash", ["-eo", "pipefail", "-c", script(text, name)], { cwd: dir, encoding: "utf8", env: { PATH: `${bin}:${process.env.PATH}`, HOME: dir, GITHUB_OUTPUT: join(dir, "output"), KS_REPO: "o/sample-code", ...env } });
  return { status: r.status, out: r.stdout + r.stderr, log: existsSync(join(bin, "log")) ? readFileSync(join(bin, "log"), "utf8") : "" };
}

test("only a draft of this tag is taken, and only with the files we built from this tree", shell, () => {
  const dir = mkdtempSync(join(tmpdir(), "ks-own-publish-"));
  const git = (...args: string[]) => spawnSync("git", ["-C", dir, "-c", "user.name=t", "-c", "user.email=t", ...args], { encoding: "utf8" }).stdout.trim();
  const names = ["sample-code-v1.3.0-macos-arm64.dmg", "sample-code-v1.3.0-windows-x64.msi", "extra-1.3.0.zip"];
  writeFileSync(join(dir, "release-build.json"), readFileSync(new URL("own-build/cargo-app.json", import.meta.url)));
  git("init", "-q");
  git("add", "release-build.json");
  git("commit", "-qm", "one");
  const sha = git("rev-parse", "HEAD"), tree = git("rev-parse", "HEAD^{tree}");
  mkdirSync(join(dir, "built"));
  for (const n of names) writeFileSync(join(dir, "built", n), n);
  const { filesSha256 } = writeChecksums(join(dir, "built"), join(dir, "built-meta"));

  mkdirSync(join(dir, "ks-core"));
  spawnSync("ln", ["-s", fileURLToPath(new URL("..", import.meta.url)), join(dir, "ks-core", "typescript")]);
  const all = [...names.map((n) => `built/${n}`), "built-meta/SHA256SUMS", "built-meta/files-sha256"];
  const draft = { id: 7, tag_name: "v1.3.0", draft: true, assets: all.map((path, i) => ({ id: 100 + i, name: path.split("/")[1] })) };
  const older = { id: 1, tag_name: "v1.2.0", draft: false, assets: [] };
  const fetch = (list: object[], ref = "v1.3.0") => run("fetch", dir, { KS_TAG: "v1.3.0", GITHUB_REF_NAME: ref }, `case "$*" in
  *"--slurp repos/o/sample-code/releases?per_page=100") echo '${JSON.stringify([[older], list])}';;
  "api repos/o/sample-code/releases/7") echo '${JSON.stringify(draft)}';;
${all.map((path, i) => `  *"octet-stream repos/o/sample-code/releases/assets/${100 + i}") cat "${path}";;`).join("\n")}
  *) exit 1;; esac`);
  assert.match(fetch([draft], "v1.2.0").out, /the run is for v1\.2\.0/);
  assert.match(fetch([]).out, /there is no draft release v1\.3\.0/);
  assert.match(fetch([{ ...draft, draft: false }]).out, /published already/);
  assert.match(fetch([draft, { ...draft, id: 8 }]).out, /2 drafts have the tag v1\.3\.0 \(numbers 7, 8\)/);
  assert.ok(!existsSync(join(dir, "draft")), "nothing was downloaded");
  const ok = fetch([draft]);
  assert.equal(ok.status, 0, ok.out);
  assert.deepEqual(readdirSync(join(dir, "draft")).sort(), all.map((p) => p.split("/")[1]).sort());
  assert.equal(JSON.parse(readFileSync(join(dir, "release", "meta", "release.json"), "utf8")).id, 7);
  assert.deepEqual(JSON.parse(readFileSync(join(dir, "release", "meta", "releases.json"), "utf8")), [older]);
  const files = (description: string) => run("files", dir, { KS_TAG: "v1.3.0", KS_PLATFORM: "all", GITHUB_SHA: sha }, `echo '[{"context":"release-files","state":"success","description":"${description}"}]'`);
  assert.match(files(`tree=${tree} files-sha256=${"0".repeat(64)}`).out, /!= draft files-sha256/);
  assert.match(files(`tree=${"1".repeat(40)} files-sha256=${filesSha256}`).out, /!= target tree/);
  assert.deepEqual(readdirSync(join(dir, "release", "files")), [], "nothing is handed on");
  const good = files(`tree=${tree} files-sha256=${filesSha256}`);
  assert.equal(good.status, 0, good.out);
  assert.deepEqual(readdirSync(join(dir, "release", "files")).sort(), [...names].sort());
  assert.match(readFileSync(join(dir, "output"), "utf8"), /^windows=sample-code-v1\.3\.0-windows-x64\.msi$/m);
  assert.match(readFileSync(join(dir, "output"), "utf8"), /^has-windows=true$/m);
  assert.match(readFileSync(join(dir, "output"), "utf8"), /^windows-files=\["sample-code-v1\.3\.0-windows-x64\.msi"\]$/m);
});

test("multi-app own-release-publish verifies two Windows MSIs via matrix and forwards --apps to verify-installer", shell, () => {
  const dir = mkdtempSync(join(tmpdir(), "ks-own-multi-"));
  const git = (...args: string[]) => spawnSync("git", ["-C", dir, "-c", "user.name=t", "-c", "user.email=t", ...args], { encoding: "utf8" }).stdout.trim();
  const names = [
    "sample-hub-v1.14.0-macos-arm64.dmg",
    "sample-hub-v1.14.0-server-macos-arm64.dmg",
    "sample-hub-v1.14.0-server-windows-x64.msi",
    "sample-hub-v1.14.0-windows-x64.msi",
  ];
  writeFileSync(join(dir, "release-build.json"), readFileSync(new URL("own-build/multi-app.json", import.meta.url)));
  git("init", "-q");
  git("add", "release-build.json");
  git("commit", "-qm", "one");
  const sha = git("rev-parse", "HEAD"), tree = git("rev-parse", "HEAD^{tree}");
  mkdirSync(join(dir, "draft"));
  for (const n of names) writeFileSync(join(dir, "draft", n), n);
  const { filesSha256 } = writeChecksums(join(dir, "draft"), join(dir, "draft"));
  mkdirSync(join(dir, "release", "meta"), { recursive: true });
  mkdirSync(join(dir, "release", "files"), { recursive: true });
  mkdirSync(join(dir, "ks-core"));
  spawnSync("ln", ["-s", fileURLToPath(new URL("..", import.meta.url)), join(dir, "ks-core", "typescript")]);

  const appsRes = run("apps", dir, {});
  assert.equal(appsRes.status, 0, appsRes.out);
  const outApps = readFileSync(join(dir, "output"), "utf8");
  const appsLine = /^apps=(.*)$/m.exec(outApps)![1];
  assert.equal(JSON.parse(appsLine).length, 2);

  writeFileSync(join(dir, "output"), "");
  const filesRes = run("files", dir, { KS_TAG: "v1.14.0", KS_PLATFORM: "all", GITHUB_SHA: sha }, `echo '[{"context":"release-files","state":"success","description":"tree=${tree} files-sha256=${filesSha256}"}]'`);
  assert.equal(filesRes.status, 0, filesRes.out);
  const outFiles = readFileSync(join(dir, "output"), "utf8");
  assert.match(outFiles, /^has-windows=true$/m);
  assert.match(outFiles, /^windows=$/m);
  const winList = JSON.parse(/^windows-files=(.*)$/m.exec(outFiles)![1]);
  assert.deepEqual(winList, [
    "sample-hub-v1.14.0-server-windows-x64.msi",
    "sample-hub-v1.14.0-windows-x64.msi",
  ]);

  // Workflow wires matrix over windows-files and passes apps to verify-installer.
  const winJob = jobs.get("verify-windows")!;
  assert.match(winJob, /fromJson\(needs\.verify-draft\.outputs\.windows-files/);
  assert.match(winJob, /file: files\/\$\{\{ matrix\.file \}\}/);
  assert.match(winJob, /apps: \$\{\{ needs\.verify-draft\.outputs\.apps \}\}/);
  const action = readFileSync(new URL("../../.github/actions/verify-installer/action.yml", import.meta.url), "utf8");
  assert.match(action, /\n  apps:\n/);
  assert.equal((action.match(/\$\{KS_APPS:\+--apps "\$KS_APPS"\}/g) ?? []).length, 2);
  const publishJob = jobs.get("publish")!;
  const baselineStep = publishJob.split("\n      - ").find((s) => s.startsWith("name: Record the download baseline"))!;
  assert.match(baselineStep, /KS_APPS: \$\{\{ needs\.verify-draft\.outputs\.apps \}\}/);
  assert.match(baselineStep, /release-verify\.mjs baseline [^\n]*\$\{KS_APPS:\+--apps "\$KS_APPS"\}/);
});

const sha256 = (text: string) => createHash("sha256").update(text).digest("hex");
const SHA = "a".repeat(40), TAG_OBJECT = "b".repeat(40);

/** A stand-in for GitHub's releases: only what is asked by number is changed. */
function github(releases: any[], refs: Record<string, any> = { "v1.3.0": { type: "commit", sha: SHA } }) {
  const log: string[] = [], state = { releases, refs, late: 0 };
  const asset = (name: string, text: string) => ({ id: 1000 + log.length, name, digest: `sha256:${sha256(text)}` });
  const exec = (cmd: string, args: string[], options: any) => {
    assert.equal(cmd, "gh");
    log.push(args.join(" "));
    if (args[0] === "release") { assert.equal(args[1], "create", "the tag's name is only for a new draft"); return ""; }
    const url = args.find((a) => /^(repos|https:)/.test(a))!, method = args[args.indexOf("-X") + 1] ?? "GET", verb = args.includes("-X") ? method : "GET";
    const path = url.replace(/^(https:\/\/uploads\.github\.com\/)?repos\/o\/a\//, ""), one = (id: string) => state.releases.find((r) => r.id === Number(id));
    let m;
    if (path === "releases?per_page=100") return JSON.stringify([state.releases]);
    if ((m = /^git\/ref\/tags\/(.+)$/.exec(path))) { if (!state.refs[m[1]]) throw Object.assign(new Error("exit 1"), { stderr: "gh: Not Found (HTTP 404)" }); return JSON.stringify({ object: state.refs[m[1]] }); }
    if ((m = /^git\/tags\/(.+)$/.exec(path))) return JSON.stringify({ object: state.refs[m[1]] });
    if ((m = /^releases\/assets\/(\d+)$/.exec(path)) && verb === "DELETE") { for (const r of state.releases) r.assets = r.assets.filter((a: any) => a.id !== Number(m![1])); return ""; }
    if ((m = /^releases\/(\d+)\/assets\?name=(.+)$/.exec(path)) && verb === "POST") {
      assert.ok(url.startsWith("https://uploads.github.com/") && args.includes("Content-Type: application/octet-stream"));
      const made = asset(m[2], readFileSync(args[args.indexOf("--input") + 1], "utf8"));
      one(m[1]).assets.push(made);
      return JSON.stringify(made);
    }
    if ((m = /^releases\/(\d+)$/.exec(path))) {
      if (verb === "DELETE") { state.releases = state.releases.filter((r) => r !== one(m![1])); return ""; }
      if (verb === "PATCH") {
        const { make_latest, ...change } = JSON.parse(options.input);
        // As GitHub does: no tag_name takes the tag away.
        Object.assign(one(m[1]), { tag_name: null }, change, { latest: make_latest });
      }
      const r = structuredClone(one(m[1]));
      if (state.late > 0) { state.late--; for (const a of r.assets) if (a.name === "SHA256SUMS.sig") a.digest = null; }
      return JSON.stringify(r);
    }
    return assert.fail(`${verb} ${path}`);
  };
  return { exec, log, state };
}

/** The verified files' sums, our signature and the draft's number, as the job `publish` has them. */
function verified(id = 7) {
  const metaDir = mkdtempSync(join(tmpdir(), "ks-own-meta-")), sums = `${sha256("dmg")}  a.dmg\n`;
  const draft = (number = id, tag = "v1.3.0") => ({ id: number, tag_name: tag, draft: true, prerelease: false, body: "the draft's notes", assets: [["a.dmg", "dmg"], ["SHA256SUMS", sums], ["files-sha256", `${sha256(sums)}\n`]].map(([name, text], i) => ({ id: number * 10 + i, name, digest: `sha256:${sha256(text)}` })) });
  writeFileSync(join(metaDir, "SHA256SUMS"), sums);
  writeFileSync(join(metaDir, "SHA256SUMS.sig"), "our signature");
  writeFileSync(join(metaDir, "release.json"), JSON.stringify(draft()));
  return { metaDir, draft };
}
const wait = async () => {};

test("the signature goes to the verified draft and that one is published, both by number", async () => {
  const { metaDir, draft } = verified();
  const gh = github([draft()]), o = { repo: "o/a", tag: "v1.3.0", sha: SHA, metaDir, exec: gh.exec, wait };
  gh.state.releases[0].assets.push({ id: 5, name: "SHA256SUMS.sig", digest: "sha256:of an earlier try" });
  attachSignature(o);
  assert.ok(gh.log.includes("api -X DELETE repos/o/a/releases/assets/5"));
  gh.state.late = 2;
  assert.equal(await publishDraft(o), 7, "GitHub may state the digest of the signature a moment later");
  const [r] = gh.state.releases;
  assert.deepEqual([r.tag_name, r.draft, r.prerelease, r.latest, r.body], ["v1.3.0", false, false, "true", "the draft's notes"]);
  assert.ok(!gh.log.some((l) => l.startsWith("release ")));
  await assert.rejects(publishDraft(o), /published already/);
  assert.throws(() => attachSignature(o), /no longer a draft/);
});

test("a system's release does not become the latest, and new notes replace the draft's", async () => {
  const { metaDir, draft } = verified();
  const gh = github([draft(7, "windows-v1.3.0")], { "windows-v1.3.0": { type: "tag", sha: TAG_OBJECT }, [TAG_OBJECT]: { type: "commit", sha: SHA } });
  const o = { repo: "o/a", tag: "windows-v1.3.0", sha: SHA, metaDir, exec: gh.exec, wait };
  writeFileSync(join(metaDir, "notes.md"), "new notes");
  attachSignature(o);
  await publishDraft(o);
  assert.deepEqual([gh.state.releases[0].latest, gh.state.releases[0].body], ["false", "new notes"]);
});

test("nothing is published when the draft, its files or the tag are not the checked ones", async () => {
  const cases: [RegExp, (gh: any, draft: any) => void][] = [
    [/2 drafts have the tag v1\.3\.0 \(numbers 9, 7\)/, (gh, draft) => gh.state.releases.unshift(draft(9))],
    [/the draft of v1\.3\.0 is now 9, not the verified 7/, (gh, draft) => { gh.state.releases[0].tag_name = "v0.0.1"; gh.state.releases.push(draft(9)); }],
    [/the verified draft 7 no longer has the tag/, (gh) => { gh.state.releases[0].tag_name = "v0.0.1"; }],
    [/a\.dmg in the release is not the verified file/, (gh) => { gh.state.releases[0].assets[0].digest = "sha256:swapped"; }],
    [/unverified file: more\.exe/, (gh) => gh.state.releases[0].assets.push({ id: 1, name: "more.exe", digest: "sha256:0" })],
    [/the release lacks SHA256SUMS\.sig/, (gh) => gh.state.releases[0].assets.pop()],
    [/SHA256SUMS\.sig in the release is not the verified file/, (gh) => { gh.state.releases[0].assets.at(-1).digest = "sha256:swapped"; }],
    [/the tag v1\.3\.0 could not be read \(GitHub: gh: Not Found/, (gh) => { gh.state.refs = {}; }],
    [/the tag v1\.3\.0 points to c{40}, not to the checked commit a{40}/, (gh) => { gh.state.refs["v1.3.0"].sha = "c".repeat(40); }],
  ];
  for (const [why, change] of cases) {
    const { metaDir, draft } = verified(), gh = github([draft()], { "v1.3.0": { type: "commit", sha: SHA } });
    const o = { repo: "o/a", tag: "v1.3.0", sha: SHA, metaDir, exec: gh.exec, wait };
    attachSignature(o);
    change(gh, draft);
    await assert.rejects(publishDraft(o), why);
    assert.ok(!gh.log.some((l) => /PATCH/.test(l)), String(why));
  }
  assert.match(tagProblem("o/a", "v1.3.0", "c".repeat(40), github([]).exec)!, /not to the checked commit/);
});

test("the upload replaces the one earlier draft by its number, and stops at a second one or a published release", () => {
  const { metaDir, draft } = verified(), filesDir = mkdtempSync(join(tmpdir(), "ks-own-files-"));
  writeFileSync(join(filesDir, "a.dmg"), "dmg");
  const upload = (gh: any) => uploadDraftRelease({ repo: "o/a", tag: "v1.3.0", title: "t", notesFile: "n.md", filesDir, metaDir, exec: gh.exec });
  const one = github([draft(7), draft(8, "v1.2.0")]);
  assert.equal(upload(one).assetCount, 3);
  assert.deepEqual([one.log[1], one.state.releases.map((r) => r.id)], ["api -X DELETE repos/o/a/releases/7", [8]]);
  assert.match(one.log[2], /^release create v1\.3\.0 --repo o\/a --draft /);
  for (const [gh, why] of [[github([draft(7), draft(8)]), /2 drafts/], [github([{ ...draft(7), draft: false }]), /published already/], [{ exec: () => { throw Object.assign(new Error("exit 1"), { stderr: "no network" }); }, log: [] }, /GitHub: no network/]] as [any, RegExp][]) {
    assert.throws(() => upload(gh), why);
    assert.ok(!gh.log.some((l: string) => /DELETE|create/.test(l)), "nothing was changed");
  }
});

test("a draft's file names stay in the folder", () => {
  const { draft } = verified(), dir = mkdtempSync(join(tmpdir(), "ks-own-files-"));
  for (const name of ["../x", ".hidden", "a\\b"]) {
    const bad = draft();
    bad.assets[0].name = name;
    assert.throws(() => fetchDraft({ repo: "o/a", tag: "v1.3.0", filesDir: join(dir, "f"), metaDir: join(dir, "m"), exec: github([bad]).exec }), /not a file name/);
  }
  assert.deepEqual(readdirSync(dir), []);
});

test("after publishing, the public release is compared with the verified files and the signature", shell, async () => {
  const { metaDir, draft } = verified(), dir = mkdtempSync(join(tmpdir(), "ks-own-public-")), bin = mkdtempSync(join(tmpdir(), "ks-gh-"));
  spawnSync("ln", ["-s", metaDir, join(dir, "meta")]);
  writeFileSync(join(metaDir, "releases.json"), "[]");
  writeFileSync(join(bin, "gh"), `#!/bin/bash\ncat "${dir}/answer"\n`);
  chmodSync(join(bin, "gh"), 0o755);
  const good = { ...draft(), draft: false };
  good.assets.push({ id: 1, name: "SHA256SUMS.sig", digest: `sha256:${sha256("our signature")}` });
  const verify = join(fileURLToPath(new URL("..", import.meta.url)), "tools", "release-verify.mjs");
  // The checks try again for a minute, so a stand-in ends the wait.
  writeFileSync(join(dir, "fast.mjs"), "const real = setTimeout; globalThis.setTimeout = (f) => real(f, 0);");
  const published = (release: object, ...more: string[]) => {
    writeFileSync(join(dir, "answer"), JSON.stringify(release));
    const r = spawnSync(process.execPath, ["--import", join(dir, "fast.mjs"), verify, "published", "--repo", "o/a", "--tag", "v1.3.0", "--version", "1.3.0", ...more], { encoding: "utf8", env: { ...process.env, PATH: `${bin}:${process.env.PATH}` } });
    return `${r.status} ${r.stdout}`;
  };
  const own = ["--assets", "--dir", dir];
  assert.match(published(good, ...own), /^0 /);
  assert.match(published({ ...good, assets: good.assets.slice(0, -1) }, ...own), /^1 [\s\S]*lacks SHA256SUMS\.sig/);
  assert.match(published({ ...good, assets: [{ ...good.assets[0], digest: "sha256:swapped" }, ...good.assets.slice(1)] }, ...own), /^1 [\s\S]*a\.dmg in the release is not the verified file/);
  assert.match(published({ ...good, id: 9 }, ...own), /^1 [\s\S]*is 9, not the verified 7/);
  assert.match(published({ ...good, assets: [] }), /^0 /, "the other workflows ask as before");
  await assert.rejects(command("published", { repo: "o/a", tag: "v1.3.0", version: "1.3.0", assets: true }), /--assets is for `published` with --dir only/);
});

test("the record on the commit itself is the last word; a parent is asked only when there is none", () => {
  const tree = "1".repeat(40), files = "2".repeat(64), old = "3".repeat(64), parent = "d".repeat(40);
  const status = (filesSha: string, state = "success", at = tree) => [{ context: "release-files", state, description: `tree=${at} files-sha256=${filesSha}` }];
  const ask = (statusesBySha: object) => evaluateReleaseFilesStatus({ statusesBySha, candidateShas: [SHA, parent], targetSha: SHA, targetTree: tree, expectedFilesSha256: files });
  assert.equal(ask({ [SHA]: [], [parent]: status(files) }).ok, true);
  assert.equal(ask({ [SHA]: status(files), [parent]: status(old) }).ok, true);
  for (const own of [status(old), status(files, "failure"), status(files, "success", "4".repeat(40)), [{ context: "release-files", state: "success", description: "?" }]]) {
    const r = ask({ [SHA]: own, [parent]: status(files) });
    assert.equal(r.ok, false);
    assert.match(r.reason, /^release-files on the target commit: /);
  }
});
