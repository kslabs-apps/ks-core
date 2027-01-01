import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import { mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import test from "node:test";
import { listCheckpoints, restoreCheckpoint, saveCheckpoint, verifyCheckpoint } from "../tools/checkpoint.mjs";

function initTempRepo(dir) {
  execFileSync("git", ["init", "-q"], { cwd: dir });
  execFileSync("git", ["config", "user.name", "Test User"], { cwd: dir });
  execFileSync("git", ["config", "user.email", "test@example.invalid"], { cwd: dir });
  writeFileSync(join(dir, "tracked.txt"), "line1\n");
  execFileSync("git", ["add", "tracked.txt"], { cwd: dir });
  execFileSync("git", ["commit", "-q", "-m", "init"], { cwd: dir });
}

test("saveCheckpoint, listCheckpoints, verifyCheckpoint, and restoreCheckpoint round-trip", () => {
  const dir = mkdtempSync(join(tmpdir(), "ks-ckpt-"));
  const store = join(dir, ".ks-checkpoints");
  try {
    initTempRepo(dir);
    mkdirSync(join(dir, "seeds"), { recursive: true });
    writeFileSync(join(dir, "tracked.txt"), "line1\nline2\n");
    writeFileSync(join(dir, "note.txt"), "scratch\n");
    writeFileSync(join(dir, "status-board.json"), JSON.stringify({ phase: "alpha" }) + "\n");
    writeFileSync(join(dir, "seeds", "sample.db"), "seed-v1");

    const saved = saveCheckpoint({ root: dir, store, label: "Before change", seedPaths: ["seeds"] });
    const listed = listCheckpoints(store);
    assert.equal(listed.length, 1);
    assert.equal(listed[0].id, saved.id);
    assert.equal(verifyCheckpoint(saved.id, store).ok, true);

    // Mutate workspace, board, and seed
    execFileSync("git", ["checkout", "--", "tracked.txt"], { cwd: dir });
    rmSync(join(dir, "note.txt"));
    writeFileSync(join(dir, "status-board.json"), JSON.stringify({ phase: "broken" }) + "\n");
    writeFileSync(join(dir, "seeds", "sample.db"), "seed-v2");

    const dry = restoreCheckpoint(saved.id, { root: dir, store, dryRun: true, applyGit: true });
    assert.equal(dry.dryRun, true);
    assert.match(readFileSync(join(dir, "status-board.json"), "utf8"), /broken/);
    assert.equal(dry.seedDiffs.length, 1);

    const restored = restoreCheckpoint(saved.id, { root: dir, store, applyGit: true });
    assert.equal(restored.dryRun, false);
    assert.match(readFileSync(join(dir, "status-board.json"), "utf8"), /alpha/);
    assert.equal(readFileSync(join(dir, "tracked.txt"), "utf8"), "line1\nline2\n");
    assert.equal(readFileSync(join(dir, "note.txt"), "utf8"), "scratch\n");

    // Tamper detection rejects corrupted snapshot before restoring
    writeFileSync(join(store, saved.id, "status-board.json"), "corrupt");
    assert.equal(verifyCheckpoint(saved.id, store).ok, false);
    assert.throws(() => restoreCheckpoint(saved.id, { root: dir, store }));
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test("checkpoint rejects path traversal in id, manifest entries, seed, and boardPath", () => {
  const dir = mkdtempSync(join(tmpdir(), "ks-ckpt-sec-"));
  const store = join(dir, ".ks-checkpoints");
  const outside = join(dir, "..", "escape-check.json");
  try {
    initTempRepo(dir);
    writeFileSync(join(dir, "status-board.json"), JSON.stringify({ phase: "ok" }) + "\n");

    // Bad id values rejected by verify and restore.
    for (const badId of ["../escape", "a/b", "a\\b", "..", "id\nctrl", ""]) {
      assert.throws(() => verifyCheckpoint(badId, store), `verify id ${JSON.stringify(badId)}`);
      assert.throws(() => restoreCheckpoint(badId, { root: dir, store }), `restore id ${JSON.stringify(badId)}`);
    }

    // Escaping seed / boardPath rejected by save.
    assert.throws(() => saveCheckpoint({ root: dir, store, seedPaths: ["../outside.db"] }));
    assert.throws(() => saveCheckpoint({ root: dir, store, boardPath: outside }));

    const saved = saveCheckpoint({ root: dir, store, label: "safe" });
    // Escaping boardPath rejected by restore.
    assert.throws(() => restoreCheckpoint(saved.id, { root: dir, store, boardPath: "../escape.json" }));

    // Tampered manifest rel entry rejected by verify and restore.
    const manifestPath = join(store, saved.id, "manifest.json");
    const manifest = JSON.parse(readFileSync(manifestPath, "utf8"));
    manifest.files["../../outside.txt"] = { bytes: 0, sha256: "deadbeef" };
    writeFileSync(manifestPath, JSON.stringify(manifest, null, 2) + "\n");
    const check = verifyCheckpoint(saved.id, store);
    assert.equal(check.ok, false);
    assert.ok(check.problems.some((p) => p.includes("parent traversal")));
    assert.throws(() => restoreCheckpoint(saved.id, { root: dir, store }));
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});
