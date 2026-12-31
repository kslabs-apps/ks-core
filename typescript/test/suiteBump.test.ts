import { test } from "node:test";
import assert from "node:assert/strict";
// @ts-ignore: a plain JavaScript module
import { cargoKsPackages, parseArgs, rewriteManifestPin, selectApps } from "../tools/suite-bump.mjs";

test("parseArgs validates tag and state", () => {
  assert.deepEqual(parseArgs(["--tag", "v0.41.0", "--dry-run"]), {
    tag: "v0.41.0",
    state: "active",
    root: "",
    dryRun: true,
    pushPrs: false,
  });
  assert.throws(() => parseArgs(["--tag", "0.41.0"]), /vX\.Y\.Z/);
  assert.throws(() => parseArgs(["--tag", "v0.41.0", "--state", "paused"]), /active.*all/);
});

test("rewriteManifestPin canonicalizes Cargo.toml and package.json URLs and tags", () => {
  const cargo = 'ks-utility = { git = "https://github.com/kslabs-apps/ks-utility", rev = "9e528ed43b", features = ["signed-update"] }\n';
  const cargoOut = rewriteManifestPin(cargo, "Cargo.toml", "v0.41.0");
  assert.equal(
    cargoOut,
    'ks-utility = { git = "https://github.com/kslabs-apps/ks-core", tag = "v0.41.0", features = ["signed-update"] }\n',
  );

  const pkg = '{\n  "dependencies": {\n    "ks-utility": "git+https://github.com/kslabs-apps/ks-utility.git#v0.40.0"\n  }\n}\n';
  const pkgOut = rewriteManifestPin(pkg, "package.json", "v0.41.0");
  assert.equal(
    pkgOut,
    '{\n  "dependencies": {\n    "ks-utility": "git+https://github.com/kslabs-apps/ks-core.git#v0.41.0"\n  }\n}\n',
  );

  const pkgCore = '{\n  "dependencies": {\n    "ks-core": "git+https://github.com/kslabs-apps/ks-utility.git#v0.40.0"\n  }\n}\n';
  const pkgCoreOut = rewriteManifestPin(pkgCore, "package.json", "v0.41.0");
  assert.equal(
    pkgCoreOut,
    '{\n  "dependencies": {\n    "ks-core": "git+https://github.com/kslabs-apps/ks-core.git#v0.41.0"\n  }\n}\n',
  );

  const wsCargo = [
    "[workspace.dependencies]",
    'ks-utility = { git = "https://github.com/kslabs-apps/ks-utility", rev = "9e528ed43b", default-features = false }',
    'ks-file-index = { git = "https://github.com/kslabs-apps/ks-core", tag = "v0.41.1" }',
    'ks-extra = { git = "https://github.com/kslabs-apps/ks-core", rev = "abcdef1" }',
    "[workspace.dependencies.ks-sub]",
    'tag = "v0.41.0"',
    'git = "https://github.com/kslabs-apps/ks-core"',
    "[dependencies]",
    'ks-utility = { workspace = true, features = ["app-update"] }',
    "ks-file-index.workspace = true",
    "",
  ].join("\n");
  assert.equal(
    rewriteManifestPin(wsCargo, "Cargo.toml", "v0.41.2"),
    [
      "[workspace.dependencies]",
      'ks-utility = { git = "https://github.com/kslabs-apps/ks-core", tag = "v0.41.2", default-features = false }',
      'ks-file-index = { git = "https://github.com/kslabs-apps/ks-core", tag = "v0.41.2" }',
      'ks-extra = { git = "https://github.com/kslabs-apps/ks-core", tag = "v0.41.2" }',
      "[workspace.dependencies.ks-sub]",
      'tag = "v0.41.2"',
      'git = "https://github.com/kslabs-apps/ks-core"',
      "[dependencies]",
      'ks-utility = { workspace = true, features = ["app-update"] }',
      "ks-file-index.workspace = true",
      "",
    ].join("\n"),
  );
  assert.deepEqual(
    cargoKsPackages(wsCargo).sort(),
    ["ks-extra", "ks-file-index", "ks-sub", "ks-utility"],
  );
});

test("selectApps filters active by default and includes all on --state all", () => {
  const reg = {
    apps: [
      { id: "a", state: "active" },
      { id: "b", state: "paused" },
      { id: "c", state: "planned" },
    ],
  };
  assert.deepEqual(selectApps(reg, "active").map((a: { id: string }) => a.id), ["a"]);
  assert.deepEqual(selectApps(reg, "all").map((a: { id: string }) => a.id), ["a", "b", "c"]);
});
