#!/usr/bin/env node
// Size and build evidence for every file a release build makes (AST-043). Node's standard library
// only. Reuses the normal build outputs; builds nothing.
//
//   node build-evidence.mjs --platform <android|mac|windows> --variant <dev|prod> --out <file.json>
//        [--app-image <dir>]... [--gradle-log <file>]... [--cache <name>=<state>]...
//        [--forbidden <patterns, one per line>] [--budgets <budgets.json>] [--root <app root>]
//        [--report] <file>...
//
// For each file: bytes and SHA-256; for an APK, AAB or other ZIP: its entries, dex files, native
// libraries by ABI, renamed natives (*.bin), the libraries it records (META-INF/*.version) and
// the largest entries. For a desktop app image (--app-image, the folder jpackage packs): the
// installed footprint, the runtime, every jar on the runtime class path with its size, native
// libraries on disk and inside jars (including renamed .bin natives). From the Gradle logs: every
// native task and whether it ran, was up to date or came from the cache, and Gradle's own task
// totals. Toolchain, variant and cache state are recorded with it. What is not found is recorded as
// zero, never left out.
//
// Gates: a forbidden module (a glob, e.g. *ffmpeg*, matched against jar names, library records
// and entry paths) fails the build, DEV or production. Missing evidence (a file that cannot be
// read) and an installed footprint more than 5% over the budgets file's "installed" figure
// (keys macosArm64App, windowsApp, with "<infix>:" for several desktop apps) fail a DEV build;
// with --report (a production build) they are reported.

import { createHash } from "node:crypto";
import { spawnSync } from "node:child_process";
import { existsSync, readFileSync, readdirSync, realpathSync, statSync, writeFileSync } from "node:fs";
import { basename, join, relative } from "node:path";
import { fileURLToPath } from "node:url";
import { inflateRawSync } from "node:zlib";

export const TOLERANCE = 0.05;
const NATIVE = /\.(so|dylib|jnilib|dll)(\.bin)?$/i;
const NATIVE_TASK = /native|ffmpeg|vlc|unrar|jni|cmake|ndk|strip\w*symbols|nativelibs/i;

/** The central directory of a ZIP (APK, AAB, JAR): [{name, size, csize, method, offset}]. */
export function zipEntries(buf) {
  const min = Math.max(0, buf.length - 65557);
  let eocd = -1;
  for (let i = buf.length - 22; i >= min; i--) if (buf.readUInt32LE(i) === 0x06054b50) { eocd = i; break; }
  if (eocd < 0) throw new Error("not a ZIP file (no end of central directory)");
  let count = buf.readUInt16LE(eocd + 10);
  let offset = buf.readUInt32LE(eocd + 16);
  // ZIP64: the real values are in the ZIP64 end record.
  if (offset === 0xffffffff || count === 0xffff) {
    const loc = eocd - 20;
    if (loc >= 0 && buf.readUInt32LE(loc) === 0x07064b50) {
      const rec = Number(buf.readBigUInt64LE(loc + 8));
      count = Number(buf.readBigUInt64LE(rec + 32));
      offset = Number(buf.readBigUInt64LE(rec + 48));
    }
  }
  const out = [];
  let p = offset;
  for (let i = 0; i < count; i++) {
    if (buf.readUInt32LE(p) !== 0x02014b50) throw new Error("a broken central directory");
    const method = buf.readUInt16LE(p + 10);
    const csize = buf.readUInt32LE(p + 20);
    const size = buf.readUInt32LE(p + 24);
    const n = buf.readUInt16LE(p + 28), x = buf.readUInt16LE(p + 30), c = buf.readUInt16LE(p + 32);
    const local = buf.readUInt32LE(p + 42);
    out.push({ name: buf.toString("utf8", p + 46, p + 46 + n), size, csize, method, offset: local });
    p += 46 + n + x + c;
  }
  return out;
}

/** The bytes of one small entry (stored or deflated). */
export function zipRead(buf, e) {
  const n = buf.readUInt16LE(e.offset + 26), x = buf.readUInt16LE(e.offset + 28);
  const data = buf.subarray(e.offset + 30 + n + x, e.offset + 30 + n + x + e.csize);
  return e.method === 0 ? data : inflateRawSync(data);
}

const glob = (pattern) => new RegExp(`^${pattern.trim().replace(/[.+^${}()|[\]\\]/g, "\\$&").replace(/\*/g, ".*").replace(/\?/g, ".")}$`, "i");

/** Evidence of one ZIP-format file. */
export function zipEvidence(buf) {
  const entries = zipEntries(buf).filter((e) => !e.name.endsWith("/"));
  const natives = entries.filter((e) => NATIVE.test(e.name));
  const abis = {};
  for (const e of natives) {
    const abi = /^lib\/([^/]+)\//.exec(e.name)?.[1] ?? "other";
    abis[abi] = (abis[abi] ?? 0) + 1;
  }
  const libraries = [];
  for (const e of entries.filter((e) => /^META-INF\/[^/]+\.version$/.test(e.name) && e.size < 256)) {
    let version = "";
    try { version = zipRead(buf, e).toString("utf8").trim(); } catch { version = "?"; }
    libraries.push(`${e.name.slice(9, -8)}:${version}`);
  }
  return {
    entries: entries.length,
    uncompressedBytes: entries.reduce((s, e) => s + e.size, 0),
    dex: entries.filter((e) => /^classes\d*\.dex$/.test(e.name) || /\/dex\/classes\d*\.dex$/.test(e.name)).map((e) => ({ name: e.name, bytes: e.size })),
    nativeLibraries: natives.map((e) => ({ path: e.name, bytes: e.size })),
    nativeByAbi: abis,
    renamedNatives: entries.filter((e) => /\.bin$/i.test(e.name)).map((e) => ({ path: e.name, bytes: e.size })),
    libraries: libraries.sort(),
    largest: [...entries].sort((a, b) => b.size - a.size).slice(0, 10).map((e) => ({ path: e.name, bytes: e.size })),
    entryNames: entries.map((e) => e.name),
  };
}

function walk(dir) {
  const out = [];
  for (const name of readdirSync(dir)) {
    const p = join(dir, name);
    const s = statSync(p, { throwIfNoEntry: false });
    if (!s) continue;
    if (s.isDirectory()) out.push(...walk(p));
    else out.push({ path: p, bytes: s.size });
  }
  return out;
}

/** Evidence of a desktop app image (the folder jpackage packs into the dmg or msi). */
export function appImageEvidence(dir) {
  const files = walk(dir);
  const rel = (p) => relative(dir, p).split("\\").join("/");
  const jars = files.filter((f) => /\.jar$/i.test(f.path) && !/(^|\/)runtime\//.test(rel(f.path)));
  const jarNatives = [];
  for (const j of jars) {
    try {
      const buf = readFileSync(j.path);
      for (const e of zipEntries(buf)) if (NATIVE.test(e.name) || /\.bin$/i.test(e.name)) jarNatives.push({ jar: basename(j.path), path: e.name, bytes: e.size, renamed: /\.bin$/i.test(e.name) });
    } catch { jarNatives.push({ jar: basename(j.path), path: "(unreadable)", bytes: 0, renamed: false }); }
  }
  const runtime = files.filter((f) => /(^|\/)runtime\//.test(rel(f.path)));
  return {
    installedBytes: files.reduce((s, f) => s + f.bytes, 0),
    files: files.length,
    runtimeBytes: runtime.reduce((s, f) => s + f.bytes, 0),
    runtimeClasspath: jars.map((j) => ({ jar: basename(j.path), bytes: j.bytes })).sort((a, b) => b.bytes - a.bytes),
    nativeLibraries: files.filter((f) => NATIVE.test(f.path) && !/(^|\/)runtime\//.test(rel(f.path))).map((f) => ({ path: rel(f.path), bytes: f.bytes })),
    nativesInJars: jarNatives,
    renamedNatives: jarNatives.filter((n) => n.renamed).length,
  };
}

/** Task outcomes from Gradle logs (plain console): native tasks and Gradle's totals. */
export function gradleEvidence(texts) {
  const tasks = new Map();
  const totals = [];
  for (const text of texts) {
    for (const m of text.matchAll(/^> Task (:\S+)(?: (UP-TO-DATE|FROM-CACHE|NO-SOURCE|SKIPPED|FAILED))?\s*$/gm)) tasks.set(m[1], m[2] ?? "EXECUTED");
    for (const m of text.matchAll(/^(\d+) actionable tasks?: (.*)$/gm)) totals.push(`${m[1]} actionable: ${m[2].trim()}`);
  }
  const native = [...tasks].filter(([t]) => NATIVE_TASK.test(t.split(":").pop())).map(([task, outcome]) => ({ task, outcome }));
  const count = (o) => [...tasks.values()].filter((x) => x === o).length;
  return { tasksSeen: tasks.size, executed: count("EXECUTED"), fromCache: count("FROM-CACHE"), upToDate: count("UP-TO-DATE"), nativeTasks: native, nativeExecuted: native.filter((n) => n.outcome === "EXECUTED").length, totals };
}

export function toolchain(root, env = process.env) {
  const java = spawnSync("java", ["-version"], { encoding: "utf8" });
  const read = (f) => (existsSync(join(root, f)) ? readFileSync(join(root, f), "utf8") : "");
  const gradle = /gradle-([\d.]+(?:-[\w.]+)?)-(?:bin|all)\.zip/.exec(read("gradle/wrapper/gradle-wrapper.properties"))?.[1] ?? "unknown";
  const versions = {};
  const toml = read("gradle/libs.versions.toml");
  const section = /\[versions\]([\s\S]*?)(\n\[|$)/.exec(toml)?.[1] ?? "";
  for (const m of section.matchAll(/^\s*([\w-]+)\s*=\s*"([^"]+)"/gm)) if (/^(kotlin|agp|android-?gradle|compose|compose-?multiplatform|ksp)$/i.test(m[1])) versions[m[1]] = m[2];
  return {
    java: `${java.stderr ?? ""}`.split("\n")[0].trim() || "unknown",
    gradle,
    ...versions,
    runner: [env.RUNNER_OS, env.RUNNER_ARCH, env.ImageOS, env.ImageVersion].filter(Boolean).join(" ") || "local",
  };
}

/** Matches of forbidden patterns: [{pattern, where}]. An empty pattern list finds nothing. */
export function forbiddenHits(patterns, names) {
  const hits = [];
  for (const p of patterns) {
    const re = glob(p);
    const where = names.find((n) => re.test(n) || re.test(n.split("/").pop()));
    if (where) hits.push({ pattern: p, where });
  }
  return hits;
}

/** The "installed" budget key of an app image: macosArm64App or windowsApp, with an infix. */
export function installedKey(platform, infix) {
  const k = platform === "mac" ? "macosArm64App" : platform === "windows" ? "windowsApp" : null;
  return k && infix ? `${infix}:${k}` : k;
}

export function evidence({ platform, variant, files, appImages = [], gradleLogs = [], caches = {}, forbidden = [], budgets = null, root = ".", report = false }) {
  const problems = [];
  const blocking = [];
  const result = { platform, variant, report, toolchain: toolchain(root), cache: caches, files: [], appImages: [], gradle: gradleEvidence(gradleLogs.filter(existsSync).map((f) => readFileSync(f, "utf8"))), forbidden: { patterns: forbidden, hits: [] }, problems: [] };
  if (gradleLogs.length && !gradleLogs.some(existsSync)) problems.push("no Gradle log to read task outcomes from");
  const names = [];
  if (files.length === 0) problems.push("missing evidence: no release file");
  for (const f of files) {
    if (!existsSync(f)) { problems.push(`missing evidence: ${f} does not exist`); continue; }
    const buf = readFileSync(f);
    const item = { name: basename(f), bytes: buf.length, sha256: createHash("sha256").update(buf).digest("hex") };
    if (/\.(apk|aab|jar|zip)$/i.test(f)) {
      try {
        const z = zipEvidence(buf);
        names.push(...z.entryNames, ...z.libraries);
        delete z.entryNames;
        Object.assign(item, z);
      } catch (e) { problems.push(`missing evidence: ${basename(f)} could not be read (${e.message})`); }
    }
    result.files.push(item);
  }
  for (const spec of appImages) {
    const [dir, infix = ""] = spec.split("|");
    if (!existsSync(dir)) { problems.push(`missing evidence: no app image at ${dir}`); continue; }
    const a = { dir: basename(dir), infix, ...appImageEvidence(dir) };
    names.push(...a.runtimeClasspath.map((j) => j.jar), ...a.nativesInJars.map((n) => `${n.jar}/${n.path}`), ...a.nativeLibraries.map((n) => n.path));
    const key = installedKey(platform, infix);
    const budget = budgets?.installed?.[key];
    if (Number.isInteger(budget) && budget > 0) {
      a.installedBudget = { key, budget, change: (a.installedBytes - budget) / budget };
      if (a.installedBudget.change > TOLERANCE) problems.push(`${a.dir}: installed footprint ${a.installedBytes} bytes is ${(a.installedBudget.change * 100).toFixed(1)}% over its budget of ${budget} (${key})`);
    } else a.installedBudget = { key, budget: null };
    result.appImages.push(a);
  }
  result.forbidden.hits = forbiddenHits(forbidden, names);
  for (const h of result.forbidden.hits) blocking.push(`forbidden module ${h.pattern} found: ${h.where}`);
  result.problems = [...blocking, ...problems];
  result.failed = blocking.length > 0 || (!report && problems.length > 0);
  return result;
}

const mb = (n) => `${(n / 1048576).toFixed(2)} MB`;

export function markdown(r) {
  const out = [`### Build evidence: ${r.platform} (${r.variant})`, ""];
  out.push(`Toolchain: ${Object.entries(r.toolchain).map(([k, v]) => `${k} ${v}`).join(", ")}.`);
  const cache = Object.entries(r.cache);
  out.push(`Cache: ${cache.length ? cache.map(([k, v]) => `${k} ${v}`).join(", ") : "none recorded"}.`, "");
  out.push("| File | Bytes | SHA-256 | Entries | Natives | Renamed .bin | Libraries |", "|---|---:|---|---:|---:|---:|---:|");
  for (const f of r.files) out.push(`| ${f.name} | ${f.bytes} | \`${f.sha256.slice(0, 16)}…\` | ${f.entries ?? "-"} | ${f.nativeLibraries?.length ?? "-"} | ${f.renamedNatives?.length ?? "-"} | ${f.libraries?.length ?? "-"} |`);
  for (const a of r.appImages) {
    out.push("", `App image ${a.dir}${a.infix ? ` (${a.infix})` : ""}: installed ${mb(a.installedBytes)} in ${a.files} files, runtime ${mb(a.runtimeBytes)}, ${a.runtimeClasspath.length} jars, ${a.nativeLibraries.length} native libraries on disk, ${a.nativesInJars.length} in jars (${a.renamedNatives} renamed .bin)${a.installedBudget?.budget ? `, ${(a.installedBudget.change * 100).toFixed(1)}% against budget` : ", no installed budget"}.`);
    out.push(`Largest jars: ${a.runtimeClasspath.slice(0, 8).map((j) => `${j.jar} ${mb(j.bytes)}`).join(", ") || "none"}.`);
  }
  const g = r.gradle;
  out.push("", `Gradle: ${g.tasksSeen} tasks seen, ${g.executed} executed, ${g.fromCache} from cache, ${g.upToDate} up to date${g.totals.length ? ` (${g.totals.join("; ")})` : ""}. Native tasks: ${g.nativeTasks.length ? g.nativeTasks.map((n) => `${n.task} ${n.outcome}`).join(", ") : "none"} (${g.nativeExecuted} executed).`);
  out.push(`Forbidden modules: ${r.forbidden.patterns.length ? (r.forbidden.hits.length ? r.forbidden.hits.map((h) => `**${h.pattern} found (${h.where})**`).join(", ") : `none found (${r.forbidden.patterns.length} patterns checked)`) : "no patterns given"}.`);
  if (r.problems.length) out.push("", ...r.problems.map((p) => `- Problem: ${p}`));
  return `${out.join("\n")}\n`;
}

function main(argv) {
  const o = { files: [], appImages: [], gradleLogs: [], caches: {}, forbidden: [], report: false };
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    const next = () => argv[++i];
    if (a === "--platform") o.platform = next();
    else if (a === "--variant") o.variant = next();
    else if (a === "--out") o.out = next();
    else if (a === "--app-image") o.appImages.push(next());
    else if (a === "--gradle-log") o.gradleLogs.push(next());
    else if (a === "--cache") { const [k, ...v] = next().split("="); o.caches[k] = v.join("=") || "unknown"; }
    else if (a === "--forbidden") o.forbidden.push(...next().split(/\r?\n/).map((s) => s.trim()).filter(Boolean));
    else if (a === "--budgets") { const f = next(); if (f && existsSync(f)) { try { o.budgets = JSON.parse(readFileSync(f, "utf8")); } catch { o.budgets = null; } } }
    else if (a === "--root") o.root = next();
    else if (a === "--report") o.report = true;
    else o.files.push(a);
  }
  if (!o.platform || !o.variant || !o.out) { console.error("usage: build-evidence.mjs --platform <p> --variant <dev|prod> --out <file.json> [options] <file>..."); return 2; }
  const r = evidence(o);
  writeFileSync(o.out, `${JSON.stringify(r, null, 2)}\n`);
  const md = markdown(r);
  console.log(md);
  if (process.env.GITHUB_STEP_SUMMARY) writeFileSync(process.env.GITHUB_STEP_SUMMARY, md, { flag: "a" });
  for (const p of r.problems) console.log(`::${r.failed ? "error" : "warning"}::${p}`);
  return r.failed ? 1 : 0;
}

if (process.argv[1] && realpathSync(fileURLToPath(import.meta.url)) === realpathSync(process.argv[1])) process.exit(main(process.argv.slice(2)));
