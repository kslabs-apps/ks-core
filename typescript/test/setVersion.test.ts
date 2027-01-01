import assert from "node:assert/strict";
import { mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import test from "node:test";
import { setVersion, versionOf } from "../tools/set-version.mjs";

test("versionOf accepts strict X.Y.Z tags and rejects invalid forms", () => {
  assert.equal(versionOf("v1.2.3"), "1.2.3");
  assert.equal(versionOf("mac-v2.0.1"), "2.0.1");
  assert.equal(versionOf("windows-v0.10.0"), "0.10.0");
  assert.equal(versionOf("3.4.5"), "3.4.5");
  for (const bad of ["", "v01.2.3", "v1.2", "v1.2.3-beta.1", "ios-v1.0.0", "1.2.3+build"]) {
    assert.throws(() => versionOf(bad), bad);
  }
});

test("setVersion updates workspace Cargo.toml and discovered Cargo.lock crates", () => {
  const dir = mkdtempSync(join(tmpdir(), "ks-setver-"));
  try {
    mkdirSync(join(dir, "crates", "alpha"), { recursive: true });
    writeFileSync(
      join(dir, "Cargo.toml"),
      '[workspace]\nmembers = ["crates/alpha"]\n\n[workspace.package]\nversion = "0.0.0"\n',
    );
    writeFileSync(
      join(dir, "crates", "alpha", "Cargo.toml"),
      '[package]\nname = "alpha"\nversion.workspace = true\n',
    );
    writeFileSync(
      join(dir, "Cargo.lock"),
      '[[package]]\nname = "alpha"\nversion = "0.0.0"\n\n[[package]]\nname = "other"\nversion = "1.0.0"\n',
    );
    const res = setVersion("v1.4.2", dir);
    assert.equal(res.version, "1.4.2");
    assert.match(readFileSync(join(dir, "Cargo.toml"), "utf8"), /version = "1\.4\.2"/);
    assert.match(readFileSync(join(dir, "Cargo.lock"), "utf8"), /name = "alpha"\nversion = "1\.4\.2"/);
    assert.match(readFileSync(join(dir, "Cargo.lock"), "utf8"), /name = "other"\nversion = "1\.0\.0"/);
    // Second call fails atomically because placeholder 0.0.0 is gone.
    assert.throws(() => setVersion("v1.4.3", dir));
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test("setVersion leaves Cargo.toml untouched when Cargo.lock placeholder is missing", () => {
  const dir = mkdtempSync(join(tmpdir(), "ks-setver-atomic-"));
  try {
    writeFileSync(join(dir, "Cargo.toml"), '[package]\nname = "demo"\nversion = "0.0.0"\n');
    writeFileSync(join(dir, "Cargo.lock"), '[[package]]\nname = "demo"\nversion = "9.9.9"\n');
    assert.throws(() => setVersion("v2.0.0", dir));
    assert.match(readFileSync(join(dir, "Cargo.toml"), "utf8"), /version = "0\.0\.0"/);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});
