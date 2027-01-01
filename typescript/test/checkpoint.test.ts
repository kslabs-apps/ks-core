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
