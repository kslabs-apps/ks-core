// Capability rules of ks-suite-check (AST-045, KU-052): what each ks-utility module, and each app target,
// may need, checked on the resolved dependency graph (typescript/tools/module-graph.mjs) and not only on
// names. Generic capability code and reusable controls live in ks-utility; app navigation, feature policy,
// branding and product flows live in the apps; tooling and test kits stay off production classpaths.
// Node's standard library only.
//
//  * ks-utility (`utilityCapabilityProblems`, run by its own CI): every module may need only the modules its
//    policy names, through production edges, and its closure is checked (a minimal host such as utility-lang
//    gets no engine; media-core, archive-engine and file-engine get no playback or UI backend); no module
//    ships a test kit on a production edge; no build file names an app; every `com.ks:` coordinate is a
//    module of ks-utility.
//  * an app (`appCapabilityProblems`): every `com.ks:` coordinate in its build files, directly or through
//    `libs.ks.*` catalog aliases, is a module of ks-utility; a test kit only in tests; an Android-only module
//    only in Android targets; and, when the app lists the modules it takes in `ks-suite-check.json`
//    (`"ks-utility-modules"`), nothing outside that list and its resolved closure.
//
// ABI checks are separate (each module's apiCheck) and keep running.

import { basename, relative } from "node:path";
import { buildEdges, closure, edgesInBuildFile, graphOf } from "./module-graph.mjs";

/** FFmpeg, libVLC, Media3, and UI toolkits: backends a pure module must not pull in. */
export const BACKENDS = [/androidx\.media3/i, /exoplayer/i, /libvlc|vlcj|uk\.co\.caprica/i, /ffmpeg|javacv|bytedeco/i, /org\.jetbrains\.compose|androidx\.compose/i];

/**
 * What each ks-utility module may need of another: its capability policy. A module with no entry is
 * checked by the rules every module has (no test kit shipped, no app named, known coordinates) until
 * one is written for it.
 */
export const MODULE_POLICY = {
  "utility-json": { ks: [], pure: true },
  "utility-app-update": { ks: ["utility-json"], pure: true },
  "utility-app-update-ui": { ks: ["utility-app-update"], pure: false }, // the one helper that opens connections (D67)
  "utility-lang": { ks: ["utility-json"], pure: true },
  "utility-theme": { ks: [], pure: true },
  "utility-pictures": { ks: [], pure: true }, // desktop and server only (ImageIO)
  "utility-selftest": { ks: [], pure: true }, // dev-only: no wrapper takes it (specs/self-test-kotlin.md)
  utility: { ks: ["utility-app-update", "utility-lang", "utility-theme"], pure: true },
  "media-core": { ks: [], pure: true },
  "archive-engine": { ks: [], pure: true },
  "file-engine": { ks: ["archive-engine"], pure: true },
  "file-engine-android": { ks: ["file-engine"], pure: false },
  "utility-applock-android": { ks: [], pure: false },
  "utility-crypto": { ks: [], pure: true },
  "utility-voice": { ks: [], pure: true },
  "utility-voice-android": { ks: ["utility-voice"], pure: false },
  "utility-journal": { ks: ["utility-json"], pure: true },
  "playback-engine": { ks: ["media-core"], pure: false },
  "playback-ui": { ks: ["playback-engine"], pure: false },
};

/**
 * Capabilities a module offers beside itself (Gradle `requireCapability("com.ks:<name>")`): variants of the
 * same module with a smaller shape, mapped to the module they select a variant of. The archive engine's
 * `archive-engine-no-unrar` is the jar without the native UnRAR library (AST-040). A capability is a
 * coordinate of ks-utility, not a module of its own: it adds nothing to an app's closure.
 */
export const CAPABILITIES = { "archive-engine-no-unrar": "archive-engine" };

/** Modules that only a development build or a test may take (D61): never com.ks:utility, never a production configuration. */
export const DEV_ONLY = new Set(["utility-selftest"]);
const devOnly = (e) => e.kind === "test" || /^(?:\w*[a-z])?[Dd]ev(?:Implementation|Api|CompileOnly|RuntimeOnly)$/.test(e.config) || e.blocks.some((b) => /\b(?:\w*[a-z])?[Dd]ev(?:Main)?\b/.test(b));

/** Modules that only Android targets may take. */
export const ANDROID_ONLY = new Set(["file-engine-android", "utility-applock-android", "utility-voice-android"]);

const TESTKIT = /(^|[-_])(testkit|test-kit)$|-testkit\b/;

/** The ks-utility modules as the resolved graph policy would see them, for closure checks. */
const policyGraph = () => new Map(Object.entries(MODULE_POLICY).map(([m, p]) => [m, new Set(p.ks)]));

/** Problems of ks-utility's own modules, from `files` (paths under the root) and `read(path)`. */
export function utilityCapabilityProblems(files, read) {
  const problems = [];
  const edges = buildEdges(files.filter((f) => f.startsWith("kotlin/")), read);
  const known = new Set([...edges.keys(), ...Object.keys(MODULE_POLICY)]);
  const production = graphOf(edges, ["production", "build-tool"]);
  for (const [m, tos] of edges) {
    const policy = MODULE_POLICY[m];
    for (const [to, kinds] of tos) {
      if (TESTKIT.test(to) && (kinds.has("production") || kinds.has("build-tool"))) problems.push(`kotlin/${m}: ${to} is a test kit on a production edge; a test kit stays in test configurations`);
      if (policy && (kinds.has("production") || kinds.has("build-tool")) && !policy.ks.includes(to)) problems.push(`kotlin/${m}: needs ${to}, which its capability policy does not allow (allowed: ${policy.ks.join(", ") || "none"}); change the module, or the policy in typescript/tools/capability-check.mjs with the owner's approval`);
    }
    if (policy) {
      const allowed = new Set([m, ...policy.ks, ...policy.ks.flatMap((d) => [...closure(d, policyGraph())])]);
      for (const c of closure(m, production)) if (!allowed.has(c)) problems.push(`kotlin/${m}: its resolved graph reaches ${c}, outside its capabilities`);
    }
  }
  // Build files: backends in pure modules, app names, unknown coordinates.
  for (const f of files.filter((f) => /^kotlin\/[\w.-]+\/(.*\/)?(build|settings)\.gradle\.kts$|^kotlin\/[\w.-]+\/gradle\/libs\.versions\.toml$/.test(f))) {
    const module = /^kotlin\/([\w.-]+)\//.exec(f)[1];
    const text = (read(f) ?? "").replace(/^\s*\/\/.*$/gm, "").replace(/^\s*#.*$/gm, "");
    if (/\/sample-host\//.test(f)) continue; // a harness, not shipped
    if (MODULE_POLICY[module]?.pure) {
      for (const re of BACKENDS) if (re.test(text)) problems.push(`${f}: ${module} must stay free of backends (${re.source.split("|")[0]}); backends belong in the playback engine`);
    }
    for (const e of edgesInBuildFile(text, [...known, "testkit", "playback-ui-testkit"])) {
      if (TESTKIT.test(e.to) && e.kind !== "test") problems.push(`${f}: ${e.to} is a test kit used outside tests (${e.config}); a test kit stays in test configurations and source sets`);
    }
    for (const m of text.matchAll(/\b(?:kumasumit\/(?=ks-)|kslabs-apps\/)([\w-]+)/g)) if (m[1] !== "ks-core" && m[1] !== "ks-utility") problems.push(`${f}: names ${m[1]}, an app's repository; ks-utility depends on no app`);
    for (const m of text.matchAll(/"com\.ks:([\w.-]+)/g)) if (!known.has(m[1]) && !(m[1] in CAPABILITIES) && !TESTKIT.test(m[1])) problems.push(`${f}: com.ks:${m[1]} is no module of ks-utility`);
  }
  return [...new Set(problems)];
}

/** The `libs.ks.*` accessors of an app's version catalogue: { accessor: module }. */
export function catalogueAliases(catalogue) {
  const out = {};
  for (const m of catalogue.matchAll(/^\s*([\w-]+)\s*=\s*\{[^}]*\bmodule\s*=\s*"com\.ks:([\w.-]+)"/gm)) out[`libs.${m[1].replaceAll("-", ".")}`] = m[2];
  return out;
}

/** The target an app build file belongs to: its first folder pair. */
export function targetOf(path) {
  const p = path.replaceAll("\\", "/");
  return /^(mobile|tv|desktop)\/[\w.-]+/.exec(p)?.[0] ?? (p.startsWith("shared/") ? "shared" : "root");
}

/**
 * Problems of an app. `files`: build files (`*.gradle.kts`) as [{ path, text }]; `catalogue`: the text of
 * gradle/libs.versions.toml; `allowed`: the app's `"ks-utility-modules"` or null.
 */
export function appCapabilityProblems(buildFiles, catalogue, allowed = null) {
  const problems = [];
  const aliases = catalogueAliases(catalogue ?? "");
  const known = new Set(Object.keys(MODULE_POLICY));
  const declared = new Set();
  const names = [...new Set([...known, ...Object.values(aliases), "playback-ui-testkit"])];
  for (const { path, text: raw } of buildFiles) {
    let text = raw;
    for (const [acc, module] of Object.entries(aliases)) text = text.replace(new RegExp(`${acc.replaceAll(".", "\\.")}(?![\\w.])`, "g"), `"com.ks:${module}"`);
    for (const m of text.matchAll(/"com\.ks:([\w.-]+)/g)) if (!names.includes(m[1]) && !(m[1] in CAPABILITIES)) problems.push(`${path}: com.ks:${m[1]} is no module of ks-utility (an app depends on no other app)`);
    const target = targetOf(path);
    for (const e of edgesInBuildFile(text, names)) {
      if (e.kind === "production" || e.kind === "build-tool") declared.add(e.to);
      if (TESTKIT.test(e.to) && e.kind !== "test") problems.push(`${path}: ${e.to} is a test kit used outside tests (${e.config}); keep it in a test configuration or source set`);
      if (DEV_ONLY.has(e.to) && !devOnly(e)) problems.push(`${path}: ${e.to} is for development builds only and is taken in ${e.config}; use devImplementation, androidTestImplementation, or a dev or test source set, so no production build holds it`);
      if (ANDROID_ONLY.has(e.to) && e.kind !== "test") {
        const android = target.startsWith("mobile/") || target.startsWith("tv/") || e.blocks.some((b) => /android/i.test(b));
        if (!android) problems.push(`${path}: ${e.to} is Android only and is taken in ${target === "root" ? "a common" : target} target; use it in the Android or TV target or an Android source set`);
      }
    }
  }
  if (allowed) {
    const graph = policyGraph();
    // A capability in the list means the module it selects a variant of.
    const permitted = new Set(allowed.map((a) => CAPABILITIES[a] ?? a));
    allowed = allowed.map((a) => CAPABILITIES[a] ?? a);
    for (const d of declared) if (known.has(d) && !permitted.has(d)) problems.push(`the app takes ks-utility's ${d}, which "ks-utility-modules" in ks-suite-check.json does not list (listed: ${allowed.join(", ") || "none"})`);
    for (const d of declared) for (const c of closure(d, graph)) if (!permitted.has(c) && !allowed.some((a) => closure(a, graph).has(c))) problems.push(`the app's ${d} brings ${c} along, which "ks-utility-modules" does not list or reach`);
  }
  return [...new Set(problems)];
}

export const relPath = (root, f) => relative(root, f).replaceAll("\\", "/");
export { basename };
