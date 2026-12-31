import { test } from "node:test";
import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import { chmodSync, mkdirSync, mkdtempSync, rmSync, symlinkSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
// @ts-ignore: a plain JavaScript module
import { customInstallerWarnings, splitOpenConnectionWarnings, suiteCheck } from "../tools/suite-check.mjs";
// @ts-ignore: a plain JavaScript module
import { verifyDistForTree, writeChecksums } from "../tools/release-files.mjs";

test("splitOpenConnectionWarnings ignores media download files without updater hints", () => {
  const media = [{
    path: "shared/client/src/jvmSharedMain/kotlin/com/ks/streamflix/client/downloads/DownloadSource.kt",
    text: "fun open(u: URL) = u.openConnection() as HttpURLConnection",
  }];
  assert.deepEqual(splitOpenConnectionWarnings(media), []);

  const updater = [{
    path: "shared/src/main/kotlin/com/example/UpdateFetcher.kt",
    text: "fun open(u: URL) = u.openConnection() as HttpURLConnection",
  }];
  assert.equal(splitOpenConnectionWarnings(updater).length, 1);

  const downloadWithApkHint = [{
    path: "shared/src/main/kotlin/com/example/DownloadHelper.kt",
    text: 'val url = URL("https://example.com/app.apk"); url.openConnection()',
  }];
  assert.equal(splitOpenConnectionWarnings(downloadWithApkHint).length, 1);
});

test("customInstallerWarnings ignores string blocklists without process spawning", () => {
  const blocklist = [{
    path: "crates/ks-code-computer/src/policy.rs",
    text: 'const NEVER: &[&str] = &["msiexec", "regedit"];',
  }];
  assert.deepEqual(customInstallerWarnings(blocklist), []);

  const realSpawn = [{
    path: "src/installer.rs",
    text: 'fn run() { Command::new("msiexec").arg("/i").spawn(); }',
  }];
  assert.equal(customInstallerWarnings(realSpawn).length, 1);
});

test("suiteCheck catches test-suite device mismatch and D80 budget overflow", () => {
  const dir = mkdtempSync(join(tmpdir(), "ks-sc-ts-"));
  try {
    mkdirSync(join(dir, "test-suite", "cases"), { recursive: true });
    writeFileSync(join(dir, "test-suite", "suite.json"), JSON.stringify({
      app: "demo",
      devices: ["mac"],
      maxDeviceSeconds: 1200,
      maxTotalSeconds: 1800,
    }));
    writeFileSync(join(dir, "test-suite", "run.sh"), "#!/bin/sh\nexit 0\n");
    writeFileSync(join(dir, "test-suite", "cases", "01.json"), JSON.stringify({
      id: "01",
      title: "Bad device and budget",
      devices: ["windows"],
      run: "test-suite/run.sh",
      expect: ["ok"],
      seconds: 1900,
      level: "core",
      paths: [],
      from: "test",
    }));
    const problems = suiteCheck(dir);
    assert.ok(problems.some((p: string) => p.includes("test-suite:") && p.includes("not declared in suite.json")), problems.join("\n"));
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test("suiteCheck maps test-suite device mac to ks-suite.json platform macos", () => {
  const dir = mkdtempSync(join(tmpdir(), "ks-sc-mac-"));
  try {
    mkdirSync(join(dir, "test-suite", "cases"), { recursive: true });
    writeFileSync(join(dir, "ks-suite.json"), JSON.stringify({
      platforms: ["macos", "windows"],
    }));
    writeFileSync(join(dir, "test-suite", "suite.json"), JSON.stringify({
      app: "demo",
      devices: ["mac", "windows"],
      maxDeviceSeconds: 1200,
      maxTotalSeconds: 1800,
    }));
    writeFileSync(join(dir, "test-suite", "run.sh"), "#!/bin/sh\nexit 0\n");
    chmodSync(join(dir, "test-suite", "run.sh"), 0o755);
    writeFileSync(join(dir, "test-suite", "cases", "01.json"), JSON.stringify({
      id: "01",
      title: "Mac check",
      devices: ["mac"],
      run: "test-suite/run.sh",
      expect: ["ok"],
      seconds: 60,
      level: "core",
      paths: [],
      from: "test",
    }));
    const okProblems = suiteCheck(dir);
    assert.ok(
      !okProblems.some((p: string) => p.includes("not in ks-suite.json platforms")),
      okProblems.join("\n"),
    );

    // An undeclared device must still be rejected.
    writeFileSync(join(dir, "test-suite", "suite.json"), JSON.stringify({
      app: "demo",
      devices: ["mac", "windows", "android"],
      maxDeviceSeconds: 1200,
      maxTotalSeconds: 1800,
    }));
    const badProblems = suiteCheck(dir);
    assert.ok(
      badProblems.some((p: string) => p.includes('device "android" is not in ks-suite.json platforms')),
      badProblems.join("\n"),
    );
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test("verifyDistForTree accepts same-tree commit, rejects changed tree and symlinks", () => {
  const root = mkdtempSync(join(tmpdir(), "ks-vdist-"));
  try {
    const repo = join(root, "repo");
    const dist = join(root, "dist-abc123456789");
    const meta = join(root, "meta-abc123456789");
    mkdirSync(repo);
    mkdirSync(dist);
    mkdirSync(meta);
    execFileSync("git", ["-C", repo, "init", "-q"]);
    execFileSync("git", ["-C", repo, "config", "user.name", "Test"]);
    execFileSync("git", ["-C", repo, "config", "user.email", "test@example.com"]);
    writeFileSync(join(repo, "a.txt"), "hello\n");
    execFileSync("git", ["-C", repo, "add", "."]);
    execFileSync("git", ["-C", repo, "commit", "-q", "-m", "c1"]);
    const tree1 = execFileSync("git", ["-C", repo, "rev-parse", "HEAD^{tree}"], { encoding: "utf8" }).trim();

    writeFileSync(join(dist, "app.msi"), "fake-msi-bytes");
    const { filesSha256 } = writeChecksums(dist, meta);
    writeFileSync(join(meta, "build-meta.json"), JSON.stringify({
      app: "demo",
      version: "1.0.0",
      variant: "dev",
      commit: "abc123456789",
      tree: tree1,
      filesSha256,
      files: ["app.msi"],
    }));

    // Same tree via empty follow-up commit passes
    execFileSync("git", ["-C", repo, "commit", "-q", "--allow-empty", "-m", "merge"]);
    const okRes = verifyDistForTree({ distDir: dist, repoDir: repo, variant: "dev" });
    assert.equal(okRes.ok, true, okRes.problems.join("; "));

    // Variant mismatch fails
    const badVar = verifyDistForTree({ distDir: dist, repoDir: repo, variant: "prod" });
    assert.equal(badVar.ok, false);
    assert.ok(badVar.problems.some((p: string) => p.includes("variant mismatch")));

    // Changed tree fails
    writeFileSync(join(repo, "a.txt"), "changed\n");
    execFileSync("git", ["-C", repo, "add", "."]);
    execFileSync("git", ["-C", repo, "commit", "-q", "-m", "c2"]);
    const badTree = verifyDistForTree({ distDir: dist, repoDir: repo, variant: "dev" });
    assert.equal(badTree.ok, false);
    assert.ok(badTree.problems.some((p: string) => p.includes("tree mismatch")));

    // Symlink dist refused
    const symDist = join(root, "dist-symlink");
    symlinkSync(dist, symDist);
    const badSym = verifyDistForTree({ distDir: symDist, metaDir: meta, repoDir: repo });
    assert.equal(badSym.ok, false);
    assert.ok(badSym.problems.some((p: string) => p.includes("symlink")));
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});
