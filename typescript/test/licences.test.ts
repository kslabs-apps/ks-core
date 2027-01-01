import assert from "node:assert/strict";
import { mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import test from "node:test";
import { allowed, checkLicences, generateNotices, parseCliArgs } from "../tools/licences.mjs";

test("allowed handles SPDX OR, AND, parens, slash, WITH, and per-crate extras", () => {
  assert.equal(allowed("MIT"), true);
  assert.equal(allowed("MIT OR Apache-2.0"), true);
  assert.equal(allowed("MIT / Apache-2.0"), true);
  assert.equal(allowed("GPL-3.0-only OR MIT"), true);
  assert.equal(allowed("(MIT OR Apache-2.0) AND BSD-3-Clause"), true);
  assert.equal(allowed("GPL-3.0-only"), false);
  assert.equal(allowed("Apache-2.0 WITH LLVM-exception"), false);
  assert.equal(allowed("MPL-2.0"), false);
  assert.equal(allowed("MPL-2.0", "MPL-2.0"), true);
  assert.equal(allowed(""), false);
});

test("checkLicences categorizes shipped, build, and test crates", () => {
  const dir = mkdtempSync(join(tmpdir(), "ks-licences-"));
  try {
    writeFileSync(join(dir, "ks-licences.json"), JSON.stringify({ appName: "Demo", packages: ["demo"], allowFor: { ok_mpl: "MPL-2.0" } }));
    const meta = {
      packages: [
        { name: "demo", version: "0.0.0", license: "MIT", manifest_path: join(dir, "Cargo.toml"), source: null },
        { name: "ok_mpl", version: "1.0.0", license: "MPL-2.0", manifest_path: join(dir, "ok_mpl/Cargo.toml"), source: "registry" },
        { name: "bad_gpl", version: "1.0.0", license: "GPL-3.0-only", manifest_path: join(dir, "bad/Cargo.toml"), source: "registry" },
      ],
    };
    const fakeCargo = (cmd, ...args) => {
      if (cmd === "metadata") return JSON.stringify(meta);
      const edges = args[args.indexOf("--edges") + 1];
      if (edges === "normal") return "demo v0.0.0\nok_mpl v1.0.0\n";
      if (edges === "normal,build") return "demo v0.0.0\nok_mpl v1.0.0\n";
      return "demo v0.0.0\nok_mpl v1.0.0\nbad_gpl v1.0.0\n";
    };
    const logs = [];
    const errs = [];
    const rc = checkLicences({ root: dir, targets: ["aarch64-apple-darwin"], execCargo: fakeCargo, log: (m) => logs.push(m), onError: (m) => errs.push(m) });
    assert.equal(rc, 1);
    assert.equal(errs.length, 1);
    assert.match(errs[0], /bad_gpl 1\.0\.0 \(only for tests\)/);
    assert.match(logs[0], /2 crates shipped/);

    const okRc = checkLicences({ root: dir, allowFor: { bad_gpl: "GPL-3.0-only" }, targets: ["aarch64-apple-darwin"], execCargo: fakeCargo, log: () => {}, onError: () => {} });
    assert.equal(okRc, 0);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test("generateNotices emits app header and crate licence text", () => {
  const dir = mkdtempSync(join(tmpdir(), "ks-notices-"));
  try {
    writeFileSync(join(dir, "LICENSE"), "MIT License text here\n");
    const meta = {
      packages: [{ name: "demo", version: "0.0.0", license: "MIT", repository: "https://example.invalid/demo", manifest_path: join(dir, "Cargo.toml"), source: null }],
    };
    const fakeCargo = (cmd) => (cmd === "metadata" ? JSON.stringify(meta) : "demo v0.0.0\n");
    const out = generateNotices({ root: dir, appName: "Sample Tool", packages: ["demo"], target: "aarch64-apple-darwin", execCargo: fakeCargo });
    assert.match(out, /^Sample Tool is made with the open source software listed here\./);
    assert.match(out, /demo 0\.0\.0/);
    assert.match(out, /MIT License text here/);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test("parseCliArgs validates --allow-for pairs", () => {
  const parsed = parseCliArgs(["check", "--allow-for", "foo=MPL-2.0"]);
  assert.equal(parsed.allowFor.foo, "MPL-2.0");
  assert.throws(() => parseCliArgs(["check", "--allow-for", "badpair"]));
});
