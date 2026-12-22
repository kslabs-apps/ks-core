// The ks-utility pin rule of ks-suite-check (AST-023, KU-050): the declarations an app MUST make
// for its stack, and what each one must say. Node's standard library only. Used by suite-check.mjs;
// the statuses are those of the suite's own `scripts/suite-status.mjs` (AST-012), so the two agree.
//
// Kotlin app    .gitmodules names the ks-utility submodule at path ks-utility; the committed tree
//               holds a gitlink there (not a folder of files); where the submodule is checked out its
//               HEAD is that commit (DRIFT otherwise), and with `requireSubmodule` it must be checked
//               out (UNINITIALIZED otherwise); the commit is the newest tag's commit.
// Tauri app     every package.json (and, when Rust code uses ks_utility, every Cargo.toml, the
//               engine crates too) that depends on ks-utility pins a tag; at least one package.json
//               does; all agree (CONFLICT otherwise); the lock files next to them (package-lock.json,
//               the workspace's Cargo.lock) exist and resolve to the commit of that tag.
//
// A pin is right when it is the newest tag. Not right: MISSING (nothing declared), CONFLICT (the
// declarations or locks disagree), STALE (an older tag), a branch, a path or an untagged form, and a
// commit. The one exception, only in a DEV build (`allowDev`) and only for the commit of ks-utility's
// main the build was given (`devCommit`, which the release workflow found on main; never a production
// build): a commit pin, in the submodule or as `#<sha>` / `rev = "<sha>"`, with locks resolving to that same commit.

import { execFileSync } from "node:child_process";
import { existsSync, readFileSync } from "node:fs";
import { basename, dirname, join, relative, resolve } from "node:path";

const TAG = /^v\d+\.\d+\.\d+$/;
const SHA = /^[0-9a-f]{7,40}$/;
const short = (s) => String(s).slice(0, 7);

const readText = (f) => { try { return readFileSync(f, "utf8"); } catch { return ""; } };

/** ks-utility declarations in a package.json text: [{ ref, kind }]; kind is tag, rev, branch or other. */
export function npmDeclarations(text) {
  const out = [];
  const add = (value) => {
    if (typeof value !== "string") return;
    const m = /^(?:git\+)?(?:https?:\/\/|ssh:\/\/git@|git@)?(?:github\.com[/:]|github:)?[\w.-]+\/ks-(?:core|utility)(?:\.git)?(?:#(.+))?$/.exec(value);
    const ref = m?.[1];
    if (!ref) out.push({ ref: value, kind: "other" });
    else out.push({ ref, kind: TAG.test(ref) ? "tag" : SHA.test(ref) ? "rev" : "branch" });
  };
  let json;
  try { json = JSON.parse(text); } catch { return null; }
  for (const field of ["dependencies", "devDependencies", "optionalDependencies", "peerDependencies", "overrides"]) {
    if (json?.[field] && typeof json[field] === "object" && "ks-utility" in json[field]) add(json[field]["ks-utility"]);
  }
  return out;
}

/** ks-utility declarations in a Cargo.toml text: [{ ref, kind }]. */
export function cargoDeclarations(text) {
  const out = [];
  const entry = (body) => {
    const field = (k) => new RegExp(`\\b${k}\\s*=\\s*"([^"]+)"`).exec(body)?.[1];
    const tag = field("tag"), rev = field("rev"), branch = field("branch");
    if (!/\bgit\s*=/.test(body)) out.push({ ref: field("path") ?? field("version") ?? "no git source", kind: "other" });
    else if (tag) out.push({ ref: tag, kind: TAG.test(tag) ? "tag" : "other" });
    else if (rev) out.push({ ref: rev, kind: "rev" });
    else out.push({ ref: branch ?? "the default branch", kind: "branch" });
  };
  const lines = text.split(/\r?\n/);
  let table = null; // the body of a [dependencies.ks-utility] table
  const flush = () => { if (table !== null) entry(table); table = null; };
  for (const line of lines) {
    if (/^\s*\[/.test(line)) {
      flush();
      if (/^\s*\[(?:[\w.-]+\.)?(?:dependencies|dev-dependencies|build-dependencies)\.ks-utility\]/.test(line)) table = "";
      continue;
    }
    if (table !== null) { table += `${line}\n`; continue; }
    if (/^\s*ks-utility(?:\.workspace)?\s*=/.test(line) || /\bpackage\s*=\s*"ks-utility"/.test(line)) entry(line);
  }
  flush();
  return out;
}

/** What a package-lock.json resolves ks-utility to: the full commits, and the refs it records. */
export function npmLockResolutions(text) {
  const shas = [...text.matchAll(/"resolved"\s*:\s*"[^"]*\/ks-(?:core|utility)(?:\.git)?#([0-9a-f]{40})"/g)].map((m) => m[1]);
  const refs = [...text.matchAll(/"ks-utility"\s*:\s*"[^"]*\/ks-(?:core|utility)(?:\.git)?#([^"\s]+)"/g)].map((m) => m[1]);
  return { shas, refs };
}

/** What a Cargo.lock resolves ks-utility to: [{ ref, sha }]. */
export function cargoLockResolutions(text) {
  return [...text.matchAll(/source\s*=\s*"git\+https:\/\/github\.com\/[\w.-]+\/ks-(?:core|utility)(?:\.git)?(?:\?(?:tag|rev|branch)=([^"#]+))?#([0-9a-f]{40})"/g)]
    .map((m) => ({ ref: m[1] ?? null, sha: m[2] }));
}

/** The ks-utility pin problems of the app at `root`. `all` is the app's files (suite-check's list). */
export function pinProblems(root, all, { newest, allowDev = false, devCommit = null, requireSubmodule = false } = {}) {
  if (!newest) return [];
  // The release workflows check "."; a search up the folders needs whole paths.
  root = resolve(root);
  all = all.map((f) => resolve(f));
  const problems = [];
  const rel = (f) => relative(root, f);
  const sameCommit = (sha, other) => other && (other.startsWith(sha) || sha.startsWith(other));
  const devOk = (sha) => allowDev && devCommit !== null && sameCommit(sha, devCommit);
  const isNewestTag = (t) => t === newest.tag;
  const stale = (t) => (TAG.test(t) ? `${t} is older than the newest tag ${newest.tag}` : `${t} is not the newest tag ${newest.tag}`);
  const manifests = all.filter((f) => /^(package\.json|Cargo\.toml)$/.test(basename(f)));
  const declared = [];
  for (const f of manifests) {
    const text = readText(f);
    if (!/ks-utility/.test(text)) continue;
    const found = basename(f) === "package.json" ? npmDeclarations(text) : cargoDeclarations(text);
    if (found === null) { problems.push(`${rel(f)}: not valid JSON, so its ks-utility pin cannot be read`); continue; }
    for (const d of found) declared.push({ ...d, file: f });
  }

  // ---- the stack
  const kotlin = existsSync(join(root, "settings.gradle.kts")) || /path\s*=\s*ks-utility\b/.test(readText(join(root, ".gitmodules")));
  const tauri = all.some((f) => basename(f) === "tauri.conf.json") || declared.length > 0;
  if (!kotlin && !tauri) {
    problems.push("the ks-utility pin cannot be checked: no settings.gradle.kts (a Kotlin app) and no tauri.conf.json or package.json/Cargo.toml naming ks-utility (a Tauri app)");
    return problems;
  }

  // ---- Kotlin: the committed gitlink and the checkout
  if (kotlin) {
    const where = "the ks-utility submodule";
    const modules = readText(join(root, ".gitmodules"));
    if (!/\[submodule "ks-utility"\][^[]*path\s*=\s*ks-utility\b/.test(modules) && !/path\s*=\s*ks-utility\b/.test(modules)) {
      problems.push(`${where}: MISSING, .gitmodules has no submodule at path ks-utility (a Kotlin app takes ks-utility as a submodule pinned to a tag)`);
    }
    let line = null;
    try { line = execFileSync("git", ["-C", root, "ls-tree", "HEAD", "ks-utility"], { encoding: "utf8", stdio: ["ignore", "pipe", "ignore"] }).trim(); } catch { /* not a git checkout */ }
    if (line === null) {
      problems.push(`${where}: the committed ks-utility link cannot be read (not a git checkout)`);
    } else if (!line) {
      problems.push(`${where}: MISSING, the committed tree has no ks-utility entry`);
    } else {
      const m = /^(\d+) \w+ ([0-9a-f]{40})\t/.exec(line);
      if (!m || m[1] !== "160000") problems.push(`${where}: ks-utility is a folder of files in the committed tree, not a submodule link; no copy of ks-utility is committed`);
      else {
        const sha = m[2];
        const ok = sha === newest.commit || devOk(sha);
        if (!ok) problems.push(`${where} pins ks-utility ${short(sha)}, not the newest tag ${newest.tag}; move the pin first (the suite's release cycle, step 1)`);
        const sub = join(root, "ks-utility");
        if (!existsSync(join(sub, ".git"))) {
          if (requireSubmodule) problems.push(`${where}: UNINITIALIZED, ks-utility is not checked out (the checkout needs submodules: true)`);
        } else {
          let head = null;
          try { head = execFileSync("git", ["-C", sub, "rev-parse", "HEAD"], { encoding: "utf8", stdio: ["ignore", "pipe", "ignore"] }).trim(); } catch { /* unreadable */ }
          if (head !== sha) problems.push(`${where}: DRIFT, the checkout is ${head ? short(head) : "unreadable"} but the repository records ${short(sha)}`);
        }
      }
    }
  }

  // ---- Tauri: the manifests, then the locks
  if (tauri) {
    const npm = declared.filter((d) => basename(d.file) === "package.json");
    const cargo = declared.filter((d) => basename(d.file) === "Cargo.toml");
    if (npm.length === 0) problems.push("ks-utility pin MISSING: no package.json depends on ks-utility (a Tauri app takes its language-file check and TypeScript helpers from it)");
    const rustUses = all.some((f) => f.endsWith(".rs") && /\bks_utility\b/.test(readText(f)));
    if (rustUses && cargo.length === 0) problems.push("ks-utility pin MISSING: Rust code uses ks_utility but no Cargo.toml depends on ks-utility");
    for (const d of declared) {
      const at = rel(d.file);
      if (d.kind === "tag") {
        if (!isNewestTag(d.ref)) problems.push(`${at} pins ks-utility ${d.ref}, not the newest tag ${newest.tag} (STALE: ${stale(d.ref)}); move the pin first (the suite's release cycle, step 1)`);
      } else if (d.kind === "rev") {
        if (!devOk(d.ref)) problems.push(`${at} pins ks-utility commit ${short(d.ref)}, not the newest tag ${newest.tag}; only a DEV build may pin a commit, and only one of ks-utility's main`);
      } else if (d.kind === "branch") {
        problems.push(`${at} pins ks-utility branch ${d.ref} (pin a tag, or in a DEV build a commit)`);
      } else {
        problems.push(`${at} pins ks-utility as "${d.ref}", not a git tag of ks-utility (pin the newest tag ${newest.tag})`);
      }
    }
    // The same pin may be written as a short or a long commit; two tags, or two different commits, disagree.
    const pinned = declared.filter((d) => d.kind === "tag" || d.kind === "rev");
    const disagree = pinned.some((a) => pinned.some((b) => (a.kind === b.kind ? (a.kind === "tag" ? a.ref !== b.ref : !sameCommit(a.ref, b.ref)) : true)));
    if (disagree) problems.push(`ks-utility pins CONFLICT: ${declared.map((d) => `${rel(d.file)} ${d.ref}`).join("; ")}`);

    // The expected commit a manifest's pin resolves to.
    const expected = (d) => (d.kind === "tag" ? (isNewestTag(d.ref) ? newest.commit : null) : d.kind === "rev" && devOk(d.ref) ? devCommit : null);
    const lockOf = (manifest, name) => {
      for (let dir = dirname(manifest); ; dir = dirname(dir)) {
        if (existsSync(join(dir, name))) return join(dir, name);
        if (dir === root || dirname(dir) === dir || !dir.startsWith(root)) return null;
      }
    };
    const seen = new Set();
    for (const d of declared) {
      const want = expected(d);
      const isNpm = basename(d.file) === "package.json";
      const lock = isNpm ? (existsSync(join(dirname(d.file), "package-lock.json")) ? join(dirname(d.file), "package-lock.json") : null) : lockOf(d.file, "Cargo.lock");
      if (!lock) { problems.push(`${rel(d.file)} pins ks-utility but ${isNpm ? "package-lock.json" : "Cargo.lock"} is MISSING: commit the lock file, it records the commit the build gets`); continue; }
      if (want === null || seen.has(`${lock}:${d.ref}`)) continue; // a manifest already reported as not right
      seen.add(`${lock}:${d.ref}`);
      const text = readText(lock);
      const matches = (sha) => (want === devCommit && want !== newest.commit ? sameCommit(sha, want) : sha === want);
      if (isNpm) {
        const { shas, refs: lockRefs } = npmLockResolutions(text);
        if (shas.length === 0) problems.push(`${rel(lock)} does not resolve ks-utility (MISSING): run npm install after moving the pin`);
        for (const sha of shas) if (!matches(sha)) problems.push(`${rel(lock)} resolves ks-utility ${short(sha)}, not ${d.ref} (${short(want)}): STALE lock file; run npm install`);
        for (const r of lockRefs) if (r !== d.ref) problems.push(`${rel(lock)} records ks-utility ${r}, ${rel(d.file)} pins ${d.ref}: CONFLICT; run npm install`);
      } else {
        const res = cargoLockResolutions(text);
        if (res.length === 0) problems.push(`${rel(lock)} does not resolve ks-utility (MISSING): run cargo update -p ks-utility after moving the pin`);
        for (const r of res) {
          if (!matches(r.sha)) problems.push(`${rel(lock)} resolves ks-utility ${short(r.sha)}, not ${d.ref} (${short(want)}): STALE lock file; run cargo update -p ks-utility`);
          else if (r.ref && r.ref !== d.ref && !sameCommit(r.ref, d.ref)) problems.push(`${rel(lock)} records ks-utility ${r.ref}, ${rel(d.file)} pins ${d.ref}: CONFLICT; run cargo update -p ks-utility`);
        }
      }
    }
  }
  return [...new Set(problems)];
}
