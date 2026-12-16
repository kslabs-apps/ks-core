#!/usr/bin/env node
// Is a failed build a download that did not work, which one more run of an unchanged tree may
// fix, or something the tree itself did (AST-024, AST-030)? One classifier for every workflow that
// retries: ks-utility-bump.yml (typescript/tools/bump-test.sh) and the release workflows. Node's
// standard library only.
//
//   node failure-class.mjs <log file>     prints "dependency-resolution" and exits 0 when one retry is
//                                         allowed; prints "deterministic" or "other" and exits 1
//
// A retry is allowed only when the log shows a dependency-resolution or download failure (Maven
// Central, the Gradle plugin portal, npm, crates.io not answering) and shows no sign that the tree
// itself is at fault: no compile error, failing test, assertion, signing or verification error, and
// no artifact that is plainly missing (404) or refused (401). A deterministic error always wins,
// so a failing test whose output happens to mention a timeout is never retried.

import { readFileSync } from "node:fs";
import { fileURLToPath } from "node:url";

/** Dependency-resolution and download failures: the network, not the tree. */
export const DEPENDENCY_PATTERNS = [
  /could not resolve plugin artifact/i,
  /Could not (GET|HEAD|resolve|download)\b/i,
  /Read timed out/i,
  /Connect(ion)? timed out/i,
  /Connection reset/i,
  /Received status code (403|429|5\d\d)\b/i,
  /status code (429|5\d\d)\b/i,
  /ETIMEDOUT|ECONNRESET|EAI_AGAIN/,
  /failed to download/i,
  /spurious network error/i,
  /Premature end of Content-Length/i,
  /Remote host terminated the handshake/i,
  /Plugin \[id: '[^']+'[^\]]*\] was not found in any of the following sources/i,
];

/** Signs that the tree is at fault: a retry would only repeat them. */
export const DETERMINISTIC_PATTERNS = [
  /^e: /m, // a Kotlin compile error
  /\bUnresolved reference\b/,
  /error\[E\d+\]/, // a Rust compile error
  /\berror TS\d+:/, // a TypeScript compile error
  /\bCompilation (error|failed)\b/i,
  /^.* > .* FAILED$/m, // a failing test case in Gradle's output
  /There were failing tests/i,
  /\bAssertion(Error|FailedError)\b/,
  /\btest result: FAILED\b/, // cargo test
  /^\s*not ok \d+/m, // node:test
  /\bTests? failed\b/i,
  /apksigner|jarsigner|codesign|signtool/i,
  /Signature (verification )?(failed|mismatch)/i,
  /verification failed|verify failed|SHA-?256 mismatch|checksum mismatch|checksum failed/i,
  /Keystore (file does not exist|was tampered)/i,
  /Could not find [\w.-]+:[\w.-]+/, // an artifact that does not exist
  /Received status code (401|404)\b/i,
];

/** "dependency-resolution" when one retry is allowed, "deterministic" when the tree is at fault, else "other". */
export function classify(log) {
  const text = String(log ?? "");
  if (DETERMINISTIC_PATTERNS.some((p) => p.test(text))) return "deterministic";
  if (DEPENDENCY_PATTERNS.some((p) => p.test(text))) return "dependency-resolution";
  return "other";
}

function main(argv) {
  if (!argv[0]) {
    console.error("usage: failure-class.mjs <log file>");
    return 2;
  }
  const cls = classify(readFileSync(argv[0], "utf8"));
  console.log(cls);
  return cls === "dependency-resolution" ? 0 : 1;
}

if (process.argv[1] && fileURLToPath(import.meta.url) === process.argv[1]) process.exit(main(process.argv.slice(2)));
