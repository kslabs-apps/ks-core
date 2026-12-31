import { test } from "node:test";
import assert from "node:assert/strict";
// @ts-ignore: plain JS module
import { GIT_OID_FULL, GIT_OID_FULL_LOWER, GIT_OID_PREFIX, isFullGitOid, isGitOidPrefix } from "../tools/git-oid.mjs";
// @ts-ignore: plain JS module
import { extractTreeSha } from "../tools/check-release-proofs.mjs";
// @ts-ignore: plain JS module
import { buildVerifiedStatusPayload } from "../tools/record-device-round.mjs";
// @ts-ignore: plain JS module
import { cargoLockResolutions, npmLockResolutions } from "../tools/pin-check.mjs";
// @ts-ignore: plain JS module
import { checkReferencedWorkflows, formatReleaseFilesDescription, parseReleaseFilesDescription } from "../tools/release-files.mjs";
// @ts-ignore: plain JS module
import { rewriteManifestPin } from "../tools/suite-bump.mjs";
// @ts-ignore: plain JS module
import { defaultRecorder } from "../tools/test-round.mjs";

const SHA1 = "a".repeat(40);
const SHA256 = "b".repeat(64);
const SHA_50 = "c".repeat(50);
const SHA_39 = "d".repeat(39);
const SHA_63 = "e".repeat(63);
const SHA_65 = "f".repeat(65);
const SHA_6 = "123456";

test("GIT_OID_FULL and GIT_OID_PREFIX accept SHA-1 (40) and SHA-256 (64) and reject malformed lengths", () => {
  assert.equal(GIT_OID_FULL.test(SHA1), true);
  assert.equal(GIT_OID_FULL.test(SHA256), true);
  assert.equal(GIT_OID_FULL.test(SHA256.toUpperCase()), true);
  assert.equal(GIT_OID_FULL_LOWER.test(SHA256), true);
  assert.equal(GIT_OID_FULL_LOWER.test(SHA256.toUpperCase()), false);

  for (const bad of ["", SHA_6, SHA_39, SHA_50, SHA_63, SHA_65, "g".repeat(40), "g".repeat(64)]) {
    assert.equal(isFullGitOid(bad), false, `should reject full OID len=${bad.length}`);
  }

  assert.equal(isGitOidPrefix("abcdef1"), true);
  assert.equal(isGitOidPrefix(SHA1), true);
  assert.equal(isGitOidPrefix(SHA256), true);
  assert.equal(isGitOidPrefix(SHA_6), false);
  assert.equal(isGitOidPrefix(SHA_65), false);
  assert.equal(GIT_OID_PREFIX.test(SHA256.toUpperCase()), true);
});

test("check-release-proofs extractTreeSha accepts 64-char SHA-256 and rejects 50-char", () => {
  assert.equal(extractTreeSha(`tree=${SHA1} mac=pass`), SHA1);
  assert.equal(extractTreeSha(`tree=${SHA256} mac=pass`), SHA256);
  assert.equal(extractTreeSha(`tree=${SHA_50} mac=pass`), null);
});

test("record-device-round accepts 64-char SHA-256 sha and tree and rejects 50-char tree", () => {
  const cleanGit = (args: string[]) => (args[0] === "status" ? "" : SHA256);
  const payload = buildVerifiedStatusPayload(
    { sha: SHA256, results: [{ platform: "mac", status: "pass", coreComplete: true }] },
    cleanGit,
  );
  assert.equal(payload.description, `tree=${SHA256} mac=pass`);

  assert.throws(
    () =>
      buildVerifiedStatusPayload(
        { sha: SHA256, tree: SHA_50, results: [{ platform: "mac", status: "pass", coreComplete: true }] },
        cleanGit,
      ),
    /full 40- or 64-char hex hash/,
  );
});

test("test-round defaultRecorder accepts 64-char SHA-256 tree and rejects 50-char tree", () => {
  const calls: string[][] = [];
  const res = defaultRecorder({
    repo: "o/app",
    sha: SHA256,
    tree: SHA256,
    results: { mac: { status: "pass", coreComplete: true } },
    dryRun: false,
    exec: (_cmd: string, args: string[]) => {
      calls.push(args);
      return "";
    },
  });
  assert.equal(res.posted, true);
  assert.equal(calls.length, 1);

  assert.throws(
    () =>
      defaultRecorder({
        repo: "o/app",
        sha: SHA256,
        tree: SHA_50,
        results: { mac: { status: "pass", coreComplete: true } },
        dryRun: false,
        exec: () => "",
      }),
    /40\/64-char tree hash/,
  );
});

test("release-files accepts 64-char SHA-256 OIDs and rejects 50-char OIDs", () => {
  const filesHash = "1".repeat(64);
  const sha1Desc = formatReleaseFilesDescription(SHA1, filesHash);
  assert.equal(sha1Desc, `tree=${SHA1} files-sha256=${filesHash}`);
  assert.equal(sha1Desc.length, 123);
  assert.deepEqual(parseReleaseFilesDescription(sha1Desc), { tree: SHA1, filesSha256: filesHash });

  const sha256Desc = formatReleaseFilesDescription(SHA256, filesHash);
  assert.equal(sha256Desc, `t=${SHA256} f=${filesHash}`);
  assert.equal(sha256Desc.length, 133);
  assert.deepEqual(parseReleaseFilesDescription(sha256Desc), { tree: SHA256, filesSha256: filesHash });

  assert.deepEqual(parseReleaseFilesDescription(`tree=${SHA256} files-sha256=${filesHash}`), {
    tree: SHA256,
    filesSha256: filesHash,
  });
  assert.equal(parseReleaseFilesDescription(`tree=${SHA_50} files-sha256=${filesHash}`), null);
  assert.equal(parseReleaseFilesDescription(`t=${SHA_50} f=${filesHash}`), null);

  const okRefs = checkReferencedWorkflows(
    { referenced_workflows: [{ path: "o/ks-core/.github/workflows/ci.yml", sha: SHA256 }] },
    SHA256,
  );
  assert.equal(okRefs.ok, true);
  const badRefs = checkReferencedWorkflows(
    { referenced_workflows: [{ path: "o/ks-core/.github/workflows/ci.yml", sha: SHA_50 }] },
    SHA_50,
  );
  assert.equal(badRefs.ok, false);
});

test("pin-check and suite-bump accept 64-char SHA-256 lock and manifest pins and reject 50-char lock SHAs", () => {
  const npmText = `"resolved": "git+ssh://git@github.com/kslabs-apps/ks-core.git#${SHA256}"\n"resolved": "git+ssh://git@github.com/kslabs-apps/ks-core.git#${SHA_50}"\n`;
  assert.deepEqual(npmLockResolutions(npmText).shas, [SHA256]);

  const cargoText = `source = "git+https://github.com/kslabs-apps/ks-core.git?rev=${SHA256}#${SHA256}"\nsource = "git+https://github.com/kslabs-apps/ks-core.git?rev=${SHA_50}#${SHA_50}"\n`;
  assert.deepEqual(cargoLockResolutions(cargoText), [{ ref: SHA256, sha: SHA256 }]);

  const pkgJson = `{"dependencies": {"ks-core": "git+https://github.com/kslabs-apps/ks-core.git#${SHA256}"}}`;
  assert.match(rewriteManifestPin(pkgJson, "package.json", "v0.42.0"), /ks-core\.git#v0\.42\.0/);

  const cargoToml = `[dependencies]\nks-utility = { git = "https://github.com/kslabs-apps/ks-core", rev = "${SHA256}" }\n`;
  assert.match(rewriteManifestPin(cargoToml, "Cargo.toml", "v0.42.0"), /tag = "v0\.42\.0"/);
});
