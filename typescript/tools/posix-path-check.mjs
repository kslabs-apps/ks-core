#!/usr/bin/env node
// Cross-platform path guard for test files (JS/TS/MJS/Rust/Kotlin).
// Flags hardcoded Windows backslashes, raw "/" concatenation with dynamic roots, and
// exact path equality assertions that break across POSIX/Windows.
// Add `// posix-path-ok` on a line to explicitly exempt intentional URL or separator tests.
//
//   node posix-path-check.mjs <dir-or-file>... [--json]
import { existsSync, readFileSync, readdirSync, statSync } from "node:fs";
import { extname, join, resolve } from "node:path";
import { pathToFileURL } from "node:url";

const TEST_EXTENSIONS = new Set([".ts", ".js", ".mjs", ".cjs", ".rs", ".kt"]);
const IGNORE_DIRS = new Set([".git", "node_modules", "target", "build", ".gradle", "dist"]);

const RULES = [
  {
    id: "raw-backslash-path",
    appliesTo: [".ts", ".js", ".mjs", ".cjs", ".rs", ".kt"],
    // Matches literal strings containing Windows drive paths ("C:\\foo\\bar") or multi-segment backslash paths ("a\\b\\c")
    pattern: /["'`](?:[A-Za-z]:\\\\[^"'`\n]+|[A-Za-z0-9_.-]+\\\\[A-Za-z0-9_.-]+\\\\[A-Za-z0-9_.-]+)["'`]/,
    message: "use path.join / PathBuf::join / File(a, b) instead of hardcoded backslash paths",
  },
  {
    id: "template-slash-join",
    appliesTo: [".ts", ".js", ".mjs", ".cjs"],
    // Matches `${root}/foo` style joins with common directory variable names
    pattern: /`\$\{(?:root|dir|tmp|temp|tmpdir|cwd|base|home|outDir|workDir|fixtureDir)[^}]*\}\/[^`]+`/,
    message: "use path.join(...) instead of template string slash concatenation",
  },
  {
    id: "exact-path-assert",
    appliesTo: [".ts", ".js", ".mjs", ".cjs"],
    // Matches assert.equal(somePath, "a/b/c") or assert.strictEqual(file, "foo\\bar")
    pattern: /assert\.(?:strict)?[Ee]qual\(\s*(?:[a-zA-Z0-9_]*(?:path|Path|file|File|dir|Dir))\s*,\s*["'][^"']*(?:\/|\\\\)[^"']*["']/,
    message: "normalize with path.join(...) before asserting equality on file paths",
  },
  {
    id: "rust-exact-path-assert",
    appliesTo: [".rs"],
    // Matches assert_eq!(foo_path.to_str(), Some("a/b")) or assert_eq!(path, "a\\b")
    pattern: /assert_eq!\([^;\n]*(?:path|file|dir)[^;\n]*,\s*(?:Some\()?"[^"]*(?:\/|\\\\)[^"]*"/,
    message: "compare PathBuf values (or normalize separators) instead of hardcoded path strings",
  },
];

export function scanText(text, filePath = "test.ts") {
  const ext = extname(filePath).toLowerCase();
  const lines = text.split(/\r?\n/);
  const findings = [];
  for (let i = 0; i < lines.length; i++) {
    const line = lines[i];
    if (line.includes("posix-path-ok")) continue;
    const trimmed = line.trim();
    if (trimmed.startsWith("//") || trimmed.startsWith("*")) continue;
    for (const rule of RULES) {
      if (!rule.appliesTo.includes(ext)) continue;
      if (rule.pattern.test(line)) {
        findings.push({
          file: filePath,
          line: i + 1,
          rule: rule.id,
          message: rule.message,
          snippet: trimmed.slice(0, 140),
        });
      }
    }
  }
  return findings;
}

export function scanTarget(targetPath) {
  const abs = resolve(targetPath);
  if (!existsSync(abs)) throw new Error(`path not found: ${targetPath}`);
  const findings = [];
  const walk = (p) => {
    const st = statSync(p);
    if (st.isDirectory()) {
      for (const name of readdirSync(p).sort()) {
        if (IGNORE_DIRS.has(name)) continue;
        walk(join(p, name));
      }
      return;
    }
    if (!TEST_EXTENSIONS.has(extname(p).toLowerCase())) return;
    findings.push(...scanText(readFileSync(p, "utf8"), p));
  };
  walk(abs);
  return findings;
}

if (import.meta.url === pathToFileURL(process.argv[1] ?? "").href) {
  try {
    const args = process.argv.slice(2);
    const json = args.includes("--json");
    const targets = args.filter((a) => a !== "--json");
    if (!targets.length) {
      console.error("usage: node posix-path-check.mjs <dir-or-file>... [--json]");
      process.exitCode = 2;
    } else {
      const findings = targets.flatMap((t) => scanTarget(t));
      if (json) {
        console.log(JSON.stringify(findings, null, 2));
      } else {
        for (const f of findings) {
          console.error(`${f.file}:${f.line} [${f.rule}] ${f.message}\n  ${f.snippet}`);
        }
        console.log(`posix-path-check: ${findings.length} finding(s)`);
      }
      process.exitCode = findings.length === 0 ? 0 : 1;
    }
  } catch (e) {
    console.error(`posix-path-check: ${e.message}`);
    process.exitCode = 1;
  }
}
