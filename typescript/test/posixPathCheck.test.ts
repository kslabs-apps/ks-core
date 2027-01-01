import assert from "node:assert/strict";
import test from "node:test";
import { scanText } from "../tools/posix-path-check.mjs";

test("scanText catches Windows backslashes, template slash joins, and raw path assertions", () => {
  const tsSample = [
    'const win = "C:\\\\Users\\\\dev\\\\file.txt";',
    'const p = `${root}/sub/file.txt`;',
    'assert.equal(outPath, "a/b/c");',
    'const ok = path.join(root, "sub", "file.txt");',
    'const exempt = `${root}/url`; // posix-path-ok',
  ].join("\n");
  const findings = scanText(tsSample, "sample.test.ts");
  assert.deepEqual(
    findings.map((f) => [f.line, f.rule]),
    [
      [1, "raw-backslash-path"],
      [2, "template-slash-join"],
      [3, "exact-path-assert"],
    ],
  );
});

test("scanText catches Rust raw path equality assertions and ignores comments", () => {
  const rsSample = [
    '// assert_eq!(dir_path.to_str(), Some("a/b"));',
    'assert_eq!(out_path.to_str(), Some("a/b"));',
    'assert_eq!(out_path, PathBuf::from("a").join("b"));',
  ].join("\n");
  const findings = scanText(rsSample, "sample.rs");
  assert.equal(findings.length, 1);
  assert.equal(findings[0].line, 2);
  assert.equal(findings[0].rule, "rust-exact-path-assert");
});
