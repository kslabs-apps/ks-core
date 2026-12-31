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
import { GIT_OID_HEX_SRC, GIT_OID_PREFIX_LOWER } from "./git-oid.mjs";

const TAG = /^v\d+\.\d+\.\d+$/;
const SHA = GIT_OID_PREFIX_LOWER;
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

const KS_GIT_URL_RE = /\bgit\s*=\s*"[^"]*\/ks-(?:core|utility)(?:\.git)?(?:[/?#][^"]*)?"/;
const KS_CRATES = new Set(["ks-utility", "ks-file-index"]);
const DEP_SECTION_RE = /^\s*\[\s*(?:(workspace)\.)?(?:target\.[^[\]]+\.)?(?:dependencies|dev-dependencies|build-dependencies)\s*\]\s*$/;
const DEP_SUBTABLE_RE = /^\s*\[\s*(?:(workspace)\.)?(?:target\.[^[\]]+\.)?(?:dependencies|dev-dependencies|build-dependencies)\.(?:"([^"]+)"|'([^']+)'|([\w-]+))\s*\]\s*$/;

function stripTomlComment(line) {
  let quote = null;
  let esc = false;
  for (let i = 0; i < line.length; i++) {
    const ch = line[i];
    if (esc) { esc = false; continue; }
    if (quote === '"') {
      if (ch === "\\") esc = true;
      else if (ch === '"') quote = null;
    } else if (quote === "'") {
      if (ch === "'") quote = null;
    } else {
      if (ch === '"' || ch === "'") quote = ch;
      else if (ch === "#") return line.slice(0, i);
    }
  }
  return line;
}

function unquoteKey(raw) {
  return raw.replace(/^["']|["']$/g, "");
}

function parseCargoDeclarations(text) {
  const out = [];
  const field = (body, k) => new RegExp(`\\b${k}\\s*=\\s*"([^"]+)"`).exec(body)?.[1];
  const entry = (dep, body, inWorkspace) => {
    const tag = field(body, "tag"), rev = field(body, "rev"), branch = field(body, "branch");
    if (!inWorkspace && /\bworkspace\s*=\s*true\b/.test(body)) {
      out.push({ dep, ref: "workspace = true", kind: "workspace", inWorkspace });
    } else if (!/\bgit\s*=/.test(body)) {
      out.push({ dep, ref: field(body, "path") ?? field(body, "version") ?? "no git source", kind: "other", inWorkspace });
    } else if (tag) {
      out.push({ dep, ref: tag, kind: TAG.test(tag) ? "tag" : "other", inWorkspace });
    } else if (rev) {
      out.push({ dep, ref: rev, kind: "rev", inWorkspace });
    } else {
      out.push({ dep, ref: branch ?? "the default branch", kind: "branch", inWorkspace });
    }
  };
  const lines = text.split(/\r?\n/);
  let inDeps = false;
  let inWorkspace = false;
  let subtable = null; // { key, inWorkspace, body }
  const flush = () => {
    if (subtable !== null) {
      const pkg = field(subtable.body, "package");
      const dep = pkg ?? subtable.key;
      if (KS_CRATES.has(subtable.key) || KS_CRATES.has(pkg) || KS_GIT_URL_RE.test(subtable.body)) {
        entry(dep, subtable.body, subtable.inWorkspace);
      }
      subtable = null;
    }
  };
  for (const rawLine of lines) {
    const line = stripTomlComment(rawLine);
    if (/^\s*\[/.test(line)) {
      flush();
      const sub = DEP_SUBTABLE_RE.exec(line);
      if (sub) {
        inDeps = false;
        inWorkspace = Boolean(sub[1]);
        subtable = { key: sub[2] ?? sub[3] ?? sub[4], inWorkspace, body: "" };
        continue;
      }
      const sec = DEP_SECTION_RE.exec(line);
      inDeps = Boolean(sec);
      inWorkspace = Boolean(sec?.[1]);
      continue;
    }
    if (subtable !== null) { subtable.body += `${line}\n`; continue; }
    if (!inDeps) continue;
    const m = /^\s*("?[\w-]+"?|'[\w-]+')(?:\.([\w.-]+))?\s*=\s*(.+)$/.exec(line);
    if (!m) continue;
    const key = unquoteKey(m[1]);
    const subKey = m[2];
    const rhs = m[3];
    const body = subKey ? `${subKey} = ${rhs}` : rhs;
    const pkg = field(body, "package");
    if (KS_CRATES.has(key) || KS_CRATES.has(pkg) || KS_GIT_URL_RE.test(body)) {
      entry(pkg ?? key, body, inWorkspace);
    }
  }
  flush();
  return out;
}

/** ks-utility / ks-core crate declarations in a Cargo.toml text: [{ ref, kind }]. */
export function cargoDeclarations(text) {
  return parseCargoDeclarations(text).map(({ ref, kind }) => ({ ref, kind }));
}

/** What a package-lock.json resolves ks-utility to: the full commits, and the refs it records. */
export function npmLockResolutions(text) {
  const re = new RegExp(`"resolved"\\s*:\\s*"[^"]*\\/ks-(?:core|utility)(?:\\.git)?#(${GIT_OID_HEX_SRC})"`, "g");
  const shas = [...text.matchAll(re)].map((m) => m[1]);
  const refs = [...text.matchAll(/"ks-utility"\s*:\s*"[^"]*\/ks-(?:core|utility)(?:\.git)?#([^"\s]+)"/g)].map((m) => m[1]);
  return { shas, refs };
}

/** What a Cargo.lock resolves ks-utility to: [{ ref, sha }]. */
export function cargoLockResolutions(text) {
  const re = new RegExp(`source\\s*=\\s*"git\\+https:\\/\\/github\\.com\\/[\\w.-]+\\/ks-(?:core|utility)(?:\\.git)?(?:\\?(?:tag|rev|branch)=([^"#]+))?#(${GIT_OID_HEX_SRC})"`, "g");
  return [...text.matchAll(re)].map((m) => ({ ref: m[1] ?? null, sha: m[2] }));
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
  const workspaceRefs = [];
  const cargoCache = new Map();
  const readCargoParsed = (f) => {
    if (!cargoCache.has(f)) cargoCache.set(f, parseCargoDeclarations(readText(f)));
    return cargoCache.get(f);
  };
  for (const f of manifests) {
    const text = readText(f);
    if (basename(f) === "package.json") {
      if (!/ks-utility/.test(text)) continue;
      const found = npmDeclarations(text);
      if (found === null) { problems.push(`${rel(f)}: not valid JSON, so its ks-utility pin cannot be read`); continue; }
      for (const d of found) declared.push({ ...d, dep: "ks-utility", file: f });
    } else {
      if (!/ks-(?:utility|core|file-index)/.test(text)) continue;
      const found = readCargoParsed(f);
      for (const d of found) {
        if (d.kind === "workspace") workspaceRefs.push({ ...d, file: f });
        else declared.push({ ...d, file: f });
      }
    }
  }
  // Resolve `workspace = true` / `.workspace = true` against the nearest ancestor `[workspace.dependencies]`.
  for (const wr of workspaceRefs) {
    let resolved = false;
    for (let dir = dirname(wr.file); ; dir = dirname(dir)) {
      const candidate = join(dir, "Cargo.toml");
      if (existsSync(candidate)) {
        const wsEntry = readCargoParsed(candidate).find((e) => e.inWorkspace && e.dep === wr.dep);
        if (wsEntry) { resolved = true; break; }
      }
      if (dir === root || dirname(dir) === dir || !dir.startsWith(root)) break;
    }
    if (!resolved) {
      problems.push(`${rel(wr.file)} declares ${wr.dep} with workspace = true, but no ancestor [workspace.dependencies] pins it`);
    }
  }

  // ---- the stack
  const kotlin = existsSync(join(root, "settings.gradle.kts")) || /path\s*=\s*ks-utility\b/.test(readText(join(root, ".gitmodules")));
  const tauri = all.some((f) => basename(f) === "tauri.conf.json") || declared.length > 0 || workspaceRefs.length > 0;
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
      const m = new RegExp(`^(\\d+) \\w+ (${GIT_OID_HEX_SRC})\\t`).exec(line);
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
      const name = d.dep ?? "ks-utility";
      if (d.kind === "tag") {
        if (!isNewestTag(d.ref)) problems.push(`${at} pins ${name} ${d.ref}, not the newest tag ${newest.tag} (STALE: ${stale(d.ref)}); move the pin first (the suite's release cycle, step 1)`);
      } else if (d.kind === "rev") {
        if (!devOk(d.ref)) problems.push(`${at} pins ${name} commit ${short(d.ref)}, not the newest tag ${newest.tag}; only a DEV build may pin a commit, and only one of ks-utility's main`);
      } else if (d.kind === "branch") {
        problems.push(`${at} pins ${name} branch ${d.ref} (pin a tag, or in a DEV build a commit)`);
      } else {
        problems.push(`${at} pins ${name} as "${d.ref}", not a git tag of ks-utility (pin the newest tag ${newest.tag})`);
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
      const depKey = isNpm ? "npm" : (d.dep ?? "ks-utility");
      if (want === null || seen.has(`${lock}:${depKey}:${d.ref}`)) continue; // a manifest already reported as not right
      seen.add(`${lock}:${depKey}:${d.ref}`);
      const text = readText(lock);
      const matches = (sha) => (want === devCommit && want !== newest.commit ? sameCommit(sha, want) : sha === want);
      if (isNpm) {
        const { shas, refs: lockRefs } = npmLockResolutions(text);
        if (shas.length === 0) problems.push(`${rel(lock)} does not resolve ks-utility (MISSING): run npm install after moving the pin`);
        for (const sha of shas) if (!matches(sha)) problems.push(`${rel(lock)} resolves ks-utility ${short(sha)}, not ${d.ref} (${short(want)}): STALE lock file; run npm install`);
        for (const r of lockRefs) if (r !== d.ref) problems.push(`${rel(lock)} records ks-utility ${r}, ${rel(d.file)} pins ${d.ref}: CONFLICT; run npm install`);
      } else {
        const name = d.dep ?? "ks-utility";
        const res = cargoLockResolutions(text);
        if (res.length === 0) problems.push(`${rel(lock)} does not resolve ${name} (MISSING): run cargo update -p ${name} after moving the pin`);
        else if (name !== "ks-utility" && !new RegExp(`name\\s*=\\s*"${name.replace(/[.*+?^${}()|[\]\\]/g, "\\$&")}"\\s*\\n(?:[^[]*\\n)?source\\s*=\\s*"git\\+https://github\\.com/[\\w.-]+/ks-(?:core|utility)`).test(text)) {
          problems.push(`${rel(lock)} does not resolve ${name} (MISSING): run cargo update -p ${name} after moving the pin`);
        }
        for (const r of res) {
          if (!matches(r.sha)) problems.push(`${rel(lock)} resolves ks-utility ${short(r.sha)}, not ${d.ref} (${short(want)}): STALE lock file; run cargo update -p ${name}`);
          else if (r.ref && r.ref !== d.ref && !sameCommit(r.ref, d.ref)) problems.push(`${rel(lock)} records ks-utility ${r.ref}, ${rel(d.file)} pins ${d.ref}: CONFLICT; run cargo update -p ${name}`);
        }
      }
    }
  }
  return [...new Set(problems)];
}
