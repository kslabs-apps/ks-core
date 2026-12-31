import { test } from "node:test";
import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";
// @ts-ignore: plain JS module
import { analyzeHotspots, moduleOf, parseGitLogNumstat } from "../tools/ks-hotspot-audit.mjs";

const here = dirname(fileURLToPath(import.meta.url));
const toolPath = join(here, "../tools/ks-hotspot-audit.mjs");

test("moduleOf groups KS-Suite paths cleanly", () => {
  assert.equal(moduleOf("shared/plugins/media/src/A.kt"), "shared/plugins/media");
  assert.equal(moduleOf("shared/server/src/Server.kt"), "shared/server");
  assert.equal(moduleOf("crates/ks-code-core/src/lib.rs"), "crates/ks-code-core");
  assert.equal(moduleOf("README.md"), "(root)");
});

test("parseGitLogNumstat and analyzeHotspots find top 3% hotspots and cross-module couplings", () => {
  const lines: string[] = [];
  // 40 files total so ceil(40 * 0.03) = 2 hotspots.
  lines.push("COMMIT:aaaaaaa");
  lines.push("100\t20\tshared/server/src/Hot.kt");
  lines.push("10\t2\tshared/plugins/alpha/src/Alpha.kt");
  lines.push("-\t-\tassets/logo.png");
  for (let i = 0; i < 37; i++) {
    lines.push(`1\t0\tdocs/file-${i}.md`);
  }
  lines.push("COMMIT:bbbbbbb");
  lines.push("80\t10\tshared/server/src/Hot.kt");
  lines.push("50\t10\tshared/plugins/alpha/src/Alpha.kt");
  lines.push("COMMIT:ccccccc");
  lines.push("5\t5\tshared/{old => new}/Renamed.kt");
  lines.push("20\t0\tshared/server/src/Hot.kt");
  lines.push("15\t5\tshared/plugins/alpha/src/Alpha.kt");

  const commits = parseGitLogNumstat(lines.join("\n"));
  assert.equal(commits.length, 3);
  assert.equal(commits[2].files[0].path, "shared/new/Renamed.kt");

  const report = analyzeHotspots(commits, { topPercent: 3, minCommitsForPair: 2 });
  assert.equal(report.fileCount, 41);
  assert.equal(report.hotspots.length, 2); // ceil(41 * 0.03) = 2
  assert.equal(report.hotspots[0].path, "shared/server/src/Hot.kt");
  assert.equal(report.hotspots[1].path, "shared/plugins/alpha/src/Alpha.kt");

  const pair = report.couplings.find(
    (c: any) => c.a === "shared/plugins/alpha" && c.b === "shared/server",
  );
  assert.ok(pair, "expected cross-module coupling between alpha and server");
  assert.equal(pair.sharedCommits, 3);
  assert.equal(pair.overlap, 1);
  assert.equal(pair.jaccard, 1);
});

test("ks-hotspot-audit CLI runs against a temporary git repo", () => {
  const root = mkdtempSync(join(tmpdir(), "ks-hotspot-"));
  const git = (...args: string[]) => execFileSync("git", ["-C", root, ...args], { encoding: "utf8" });
  const write = (rel: string, text: string) => {
    mkdirSync(dirname(join(root, rel)), { recursive: true });
    writeFileSync(join(root, rel), text);
  };
  try {
    git("init", "-q");
    write("shared/server/A.kt", "v1\n");
    write("desktop/mac/B.kt", "v1\n");
    git("add", ".");
    git("-c", "user.email=test@example.com", "-c", "user.name=Test", "commit", "-q", "-m", "c1");

    write("shared/server/A.kt", "v1\nv2\n");
    write("desktop/mac/B.kt", "v1\nv2\n");
    git("add", ".");
    git("-c", "user.email=test@example.com", "-c", "user.name=Test", "commit", "-q", "-m", "c2");

    const out = execFileSync(process.execPath, [toolPath, root, "--days", "90", "--json"], { encoding: "utf8" });
    const report = JSON.parse(out);
    assert.equal(report.commitCount, 2);
    assert.equal(report.hotspots.length, 1);
    assert.ok(report.couplings.some((c: any) => c.a === "desktop/mac" && c.b === "shared/server" && c.sharedCommits === 2));
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});
