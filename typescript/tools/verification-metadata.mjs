#!/usr/bin/env node
// Gradle dependency verification for production builds (D44, D45). Node's standard library only.
//
//   node verification-metadata.mjs check <app root> [--dev]
//       The app's gradle/verification-metadata.xml must exist, be committed, verify metadata (POMs
//       and module files, not only jars) and give a SHA-256 (or SHA-512) for every artifact; a
//       trusted artifact is allowed only for sources and javadoc. Exit 1 on a problem; with --dev
//       the problems are warnings and the exit is 0 (a DEV build shows them early, a production
//       build stops on them).
//   node verification-metadata.mjs merge <out> <in.xml>...
//       One file from the per-system files a DEV build writes (Linux for Android, macOS, Windows:
//       Compose Desktop and others resolve per-system artifacts), for the app's writer to review
//       and commit. Two files that give one artifact different checksums stop the merge, except a
//       plugin marker POM (below), whose checksums are kept together.
//   node verification-metadata.mjs markers <file.xml> [--all]
//       Gradle plugins are published to Maven Central and the Gradle Plugin Portal, and some files
//       differ in bytes between the two (2026-12-14, JaiPlayer JP-040: the plugin marker POMs of
//       kotlin.jvm, kotlin.multiplatform, kotlin.plugin.compose and compose, compose-gradle-plugin's
//       .module, hot-reload-gradle-plugin's .jar and .module). Gradle records only the copy it
//       fetched, and a build that resolves from the other source, or restores a cache that did, is
//       refused. This fetches each plugin file (markers and every module named *gradle-plugin*;
//       with --all, every artifact in the file) from both and records the other's SHA-256 as
//       <also-trust>. Run by the DEV job that writes the file (with --all); the app's writer
//       reviews it like the rest.
//
// The workflow also runs Gradle with org.gradle.dependency.verification=strict, so a cached or
// downloaded artifact whose checksum does not match fails the build.

import { execFileSync } from "node:child_process";
import { createHash } from "node:crypto";
import { existsSync, readFileSync, realpathSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { fileURLToPath } from "node:url";

export const FILE = "gradle/verification-metadata.xml";
const TRUST_ALLOWED = /-(sources|javadoc)/;

/** Components of a verification file: [{key, attrs, artifacts: Map(name -> inner xml)}]. */
export function parse(text) {
  const components = [];
  const re = /<component\s+([^>]*?)>([\s\S]*?)<\/component>/g;
  for (let m; (m = re.exec(text)); ) {
    const attr = (n) => new RegExp(`\\b${n}="([^"]*)"`).exec(m[1])?.[1] ?? "";
    const artifacts = new Map();
    const ar = /<artifact\s+name="([^"]+)"[^>]*>([\s\S]*?)<\/artifact>/g;
    for (let a; (a = ar.exec(m[2])); ) artifacts.set(a[1], a[2]);
    components.push({ key: `${attr("group")}:${attr("name")}:${attr("version")}`, attrs: m[1].trim(), artifacts });
  }
  return components;
}

/** The checksums an artifact block gives, by kind: {sha256: [..], sha512: [..], pgp: n}. */
export function sums(inner) {
  const pick = (kind) => [...inner.matchAll(new RegExp(`<${kind}\\s+value="([0-9a-fA-F]+)"`, "g"))].map((x) => x[1].toLowerCase());
  const also = (kind) => [...inner.matchAll(new RegExp(`<${kind}[^>]*>[\\s\\S]*?<\\/${kind}>`, "g"))].flatMap((b) => [...b[0].matchAll(/<also-trust\s+value="([0-9a-fA-F]+)"/g)].map((x) => x[1].toLowerCase()));
  return { sha256: [...pick("sha256"), ...also("sha256")], sha512: [...pick("sha512"), ...also("sha512")], pgp: (inner.match(/<pgp\s/g) ?? []).length };
}

/** Problems with a verification file's text (an empty list: good for a production build). */
export function problems(text) {
  const out = [];
  if (!/<verification-metadata[\s>]/.test(text)) return ["it is not a Gradle verification-metadata file"];
  if (!/<verify-metadata>\s*true\s*<\/verify-metadata>/.test(text)) out.push("<verify-metadata> is not true: POM and module files would go unchecked");
  const trusted = [...text.matchAll(/<trust\s+([^>]*?)\/?>/g)].map((m) => m[1]);
  for (const t of trusted) if (!TRUST_ALLOWED.test(t)) out.push(`a trusted artifact without a checksum (${t.trim()}): only sources and javadoc may be trusted`);
  const components = parse(text);
  if (components.length === 0) out.push("no component is listed: generate the file (DEV input write-verification-metadata)");
  let missing = 0;
  const examples = [];
  for (const c of components) {
    for (const [name, inner] of c.artifacts) {
      const s = sums(inner);
      if (s.sha256.length === 0 && s.sha512.length === 0) { missing += 1; if (examples.length < 3) examples.push(`${c.key} ${name}`); }
    }
  }
  if (missing) out.push(`${missing} artifact(s) have no SHA-256 or SHA-512 checksum (e.g. ${examples.join(", ")})`);
  return out;
}

/** A short count for the summary. */
export function counts(text) {
  const components = parse(text);
  let artifacts = 0;
  for (const c of components) artifacts += c.artifacts.size;
  return { components: components.length, artifacts };
}

/** The app's own settings that would weaken verification (overridden by the workflow, but said). */
export function propertyProblems(root) {
  const out = [];
  for (const f of ["gradle.properties", "buildSrc/gradle.properties"]) {
    const p = join(root, f);
    if (!existsSync(p)) continue;
    const m = /^\s*org\.gradle\.dependency\.verification\s*=\s*(\S+)/m.exec(readFileSync(p, "utf8"));
    if (m && m[1] !== "strict") out.push(`${f} sets org.gradle.dependency.verification=${m[1]}; production builds run strict regardless`);
  }
  return out;
}

/** Whether a path is committed in the git repository at root (null: not a git repository). */
function committed(root, path) {
  try { execFileSync("git", ["-C", root, "ls-files", "--error-unmatch", path], { stdio: "ignore" }); return true; } catch (e) {
    try { execFileSync("git", ["-C", root, "rev-parse", "HEAD"], { stdio: "ignore" }); return false; } catch { return null; }
  }
}

export function check(root) {
  const file = join(root, FILE);
  if (!existsSync(file)) return { problems: [`no ${FILE}: a production build verifies every dependency by its SHA-256 (D45); generate it with the DEV input write-verification-metadata, review it and commit it`], notes: [] };
  const text = readFileSync(file, "utf8");
  const found = problems(text);
  if (committed(root, FILE) === false) found.push(`${FILE} is not committed`);
  const notes = propertyProblems(root);
  const wrapper = join(root, "gradle/wrapper/gradle-wrapper.properties");
  if (existsSync(wrapper) && !/^\s*distributionSha256Sum\s*=\s*[0-9a-f]{64}\s*$/m.test(readFileSync(wrapper, "utf8"))) notes.push("gradle-wrapper.properties has no distributionSha256Sum: the Gradle distribution itself is not checked");
  return { problems: found, notes, ...counts(text) };
}

const MARKER = /\.gradle\.plugin-[^/]+\.pom$/;
/** A file the Portal may serve itself: a plugin marker or a file of a *gradle-plugin* module. */
const PLUGIN_FILE = (key, name) => MARKER.test(name) || /gradle[-.]plugin/.test(key.split(":")[1] ?? "");
export const SOURCES = ["https://repo.maven.apache.org/maven2", "https://plugins.gradle.org/m2"];

/** An artifact block with these SHA-256 values trusted too (as Gradle writes <also-trust>). */
export function withAlsoTrust(inner, extra) {
  const have = sums(inner).sha256;
  const add = [...new Set(extra.map((x) => x.toLowerCase()))].filter((x) => !have.includes(x));
  if (add.length === 0) return inner;
  const lines = add.map((v) => `               <also-trust value="${v}"/>`).join("\n");
  // <sha256 value=".." origin=".."/> becomes <sha256 ...> <also-trust/> </sha256>
  const selfClosing = /<sha256(\s+[^>]*?)\s*\/>/;
  if (selfClosing.test(inner)) return inner.replace(selfClosing, (_, a) => `<sha256${a}>\n${lines}\n            </sha256>`);
  const open = /<\/sha256>/;
  if (open.test(inner)) return inner.replace(open, `${lines.trimStart() ? `\n${lines}\n            ` : ""}</sha256>`);
  return `${inner}\n            <sha256 value="${add[0]}" origin="Plugin marker, both sources">${add.slice(1).map((v) => `\n               <also-trust value="${v}"/>`).join("")}</sha256>\n         `;
}

/** The URL of an artifact of a component (group:name:version) under a Maven repository. */
export function artifactUrl(base, key, name) {
  const [group, module, version] = key.split(":");
  return `${base}/${group.replaceAll(".", "/")}/${module}/${version}/${name}`;
}

/**
 * Records, for every plugin file (every artifact with all), the SHA-256 of both sources.
 * Returns {text, changed: [..], failed: [..], checked}.
 */
export async function markers(text, fetchSha = fetchSha256, { all = false, parallel = 16 } = {}) {
  const changed = [], failed = [];
  const work = [];
  for (const c of parse(text)) for (const [name, inner] of c.artifacts) if (all || PLUGIN_FILE(c.key, name)) work.push({ key: c.key, name, inner });
  const results = new Array(work.length);
  let next = 0;
  const one = async () => {
    for (let i; (i = next++) < work.length; ) {
      const { key, name } = work[i];
      const found = [];
      for (const base of SOURCES) {
        try { const sha = await fetchSha(artifactUrl(base, key, name)); if (sha) found.push(sha); } catch (e) { failed.push(`${key} ${name} from ${base}: ${e.message}`); }
      }
      results[i] = found;
    }
  };
  await Promise.all(Array.from({ length: Math.max(1, Math.min(parallel, work.length)) }, one));
  let out = text;
  work.forEach(({ key, name, inner }, i) => {
    const updated = withAlsoTrust(inner, results[i] ?? []);
    if (updated === inner) return;
    changed.push(`${key} ${name}`);
    // The artifact inside its own component (two components may have a file of the same name).
    const [group, module, version] = key.split(":");
    const head = `<component group="${group}" name="${module}" version="${version}"`;
    const at = out.indexOf(head);
    const end = out.indexOf("</component>", at);
    const block = out.slice(at, end);
    out = out.slice(0, at) + block.replace(`<artifact name="${name}">${inner}</artifact>`, `<artifact name="${name}">${updated}</artifact>`) + out.slice(end);
  });
  return { text: out, changed, failed, checked: work.length };
}

async function fetchSha256(url) {
  const res = await fetch(url, { redirect: "follow" });
  if (res.status === 404) return null;
  if (!res.ok) throw new Error(`HTTP ${res.status}`);
  return createHash("sha256").update(Buffer.from(await res.arrayBuffer())).digest("hex");
}

/** One file from several: the union of their components and artifacts. Throws on a conflict. */
export function merge(texts) {
  if (texts.length === 0) throw new Error("nothing to merge");
  const head = texts[0].slice(0, texts[0].search(/<components>/) >= 0 ? texts[0].search(/<components>/) : texts[0].search(/<\/verification-metadata>/));
  const all = new Map();
  const conflicts = [];
  for (const text of texts) {
    for (const c of parse(text)) {
      const into = all.get(c.key) ?? { attrs: c.attrs, artifacts: new Map() };
      for (const [name, inner] of c.artifacts) {
        const had = into.artifacts.get(name);
        if (had !== undefined) {
          const a = sums(had), b = sums(inner);
          const same = (x, y) => x.length === 0 || y.length === 0 || x.some((v) => y.includes(v));
          if (!same(a.sha256, b.sha256) || !same(a.sha512, b.sha512)) {
            // A plugin marker differs by source, not by system: keep both (see markers).
            if (PLUGIN_FILE(c.key, name) && b.sha256.length) into.artifacts.set(name, withAlsoTrust(had, b.sha256));
            else conflicts.push(`${c.key} ${name}`);
          }
          continue;
        }
        into.artifacts.set(name, inner);
      }
      all.set(c.key, into);
    }
  }
  if (conflicts.length) throw new Error(`different checksums for one artifact: ${conflicts.join(", ")}`);
  const body = [...all.entries()].sort(([a], [b]) => (a < b ? -1 : a > b ? 1 : 0)).map(([, c]) => {
    const arts = [...c.artifacts.entries()].sort(([a], [b]) => (a < b ? -1 : a > b ? 1 : 0)).map(([n, inner]) => `         <artifact name="${n}">${inner}</artifact>`);
    return `      <component ${c.attrs}>\n${arts.join("\n")}\n      </component>`;
  });
  return `${head.trimEnd()}\n   <components>\n${body.join("\n")}\n   </components>\n</verification-metadata>\n`;
}

async function main(argv) {
  const [cmd, ...rest] = argv;
  if (cmd === "check" && rest[0]) {
    const dev = rest.includes("--dev");
    const r = check(rest[0]);
    const level = dev ? "warning" : "error";
    for (const p of r.problems) console.log(`::${level}::dependency verification: ${p}`);
    for (const n of r.notes) console.log(`::notice::dependency verification: ${n}`);
    if (r.problems.length === 0) console.log(`dependency verification: ${FILE} lists ${r.components} components, ${r.artifacts} artifacts, each with a SHA-256 (or SHA-512)`);
    if (process.env.GITHUB_STEP_SUMMARY) {
      const line = r.problems.length === 0 ? `Dependency verification: strict, ${r.components} components and ${r.artifacts} artifacts in \`${FILE}\`.` : `Dependency verification: **${dev ? "not ready (production builds will fail)" : "failed"}**: ${r.problems.join("; ")}.`;
      writeFileSync(process.env.GITHUB_STEP_SUMMARY, `${line}\n`, { flag: "a" });
    }
    return r.problems.length && !dev ? 1 : 0;
  }
  if (cmd === "merge" && rest.length >= 2) {
    const [out, ...inputs] = rest;
    try { writeFileSync(out, merge(inputs.map((f) => readFileSync(f, "utf8")))); } catch (e) { console.log(`::error::${e.message}`); return 1; }
    const r = problems(readFileSync(out, "utf8"));
    console.log(`merged ${inputs.length} file(s) into ${out}: ${JSON.stringify(counts(readFileSync(out, "utf8")))}`);
    for (const p of r) console.log(`::warning::${p}`);
    return 0;
  }
  if (cmd === "markers" && rest[0]) {
    const r = await markers(readFileSync(rest[0], "utf8"), undefined, { all: rest.includes("--all") });
    writeFileSync(rest[0], r.text);
    for (const f of r.failed) console.log(`::warning::plugin marker not fetched: ${f}`);
    console.log(`plugin files: ${r.checked} checked on Maven Central and the Gradle Plugin Portal, ${r.changed.length} recorded with both sources' SHA-256${r.changed.length ? `: ${r.changed.join(", ")}` : ""}`);
    return r.failed.length ? 1 : 0;
  }
  console.error("usage: verification-metadata.mjs check <app root> [--dev] | merge <out> <in.xml>... | markers <file.xml> [--all]");
  return 2;
}

if (process.argv[1] && realpathSync(fileURLToPath(import.meta.url)) === realpathSync(process.argv[1])) main(process.argv.slice(2)).then((code) => process.exit(code));
