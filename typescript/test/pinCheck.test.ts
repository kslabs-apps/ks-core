// The ks-utility pin rule of ks-suite-check (typescript/tools/pin-check.mjs, AST-023): the declarations
// each stack must make, and what they must say, on apps made in a temporary folder.
import { test } from "node:test";
import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import { mkdirSync, mkdtempSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";
// @ts-ignore: a plain JavaScript module
import { suiteCheck, PLATFORM_FOLDERS } from "../tools/suite-check.mjs";
// @ts-ignore: a plain JavaScript module
import { cargoDeclarations, cargoLockResolutions, npmDeclarations, npmLockResolutions } from "../tools/pin-check.mjs";

const langTool = join(dirname(fileURLToPath(import.meta.url)), "../tools/lang.mjs");
const NEW = { tag: "v0.30.0", commit: "d".repeat(40) };
const OLD = { tag: "v0.29.0", commit: "a".repeat(40) };
const DEV = "e".repeat(40);

function write(root: string, path: string, text: string) {
  mkdirSync(dirname(join(root, path)), { recursive: true });
  writeFileSync(join(root, path), text);
}
const git = (root: string, ...a: string[]) => execFileSync("git", ["-C", root, "-c", "user.email=t@t", "-c", "user.name=t", ...a], { encoding: "utf8", env: { ...process.env, GIT_CONFIG_COUNT: "1", GIT_CONFIG_KEY_0: "protocol.file.allow", GIT_CONFIG_VALUE_0: "always" } }).trim();

/** An app that keeps every rule except the pin, which the caller declares. */
function base(): string {
  const root = mkdtempSync(join(tmpdir(), "ks-pin-"));
  for (const p of PLATFORM_FOLDERS) write(root, `${p}/README.md`, "x");
  write(root, "mobile/android/build.gradle.kts", 'android { defaultConfig { versionName = providers.gradleProperty("versionName").get() } }\n');
  write(root, "desktop/mac/build.gradle.kts", 'compose.desktop { application { nativeDistributions { macOS { iconFile.set(file("icon.icns")) } } } }\n');
  write(root, "shared/src/Updates.kt", "import com.ks.utility.appupdate.AppUpdate\nval x = AppUpdate\n");
  write(root, "shared/lang/en.json", '{\n  "app.title": "KS App"\n}\n');
  write(root, "shared/lang/hi.json", '{\n  "app.title": "KS ऐप"\n}\n');
  write(root, "specs/issues.md", "---\ntype: Reference\n---\n\n# Issues\n\n| ID | Found | Platform | Issue | Status | Fixed in | Test |\n|---|---|---|---|---|---|---|\n");
  return root;
}

interface Tauri { tag?: string; sha?: string; engineTag?: string; npmRef?: string; lockSha?: string; cargoLockSha?: string; cargoLockTag?: string; npmLock?: boolean; cargoLock?: boolean; cargoDecl?: string; engine?: boolean }
/** A Tauri app: shared/package.json, shared/src-tauri/Cargo.toml and engine/Cargo.toml, their locks, a Rust file that uses ks_utility. */
function tauri(o: Tauri = {}): string {
  const root = base();
  const tag = o.tag ?? NEW.tag, sha = o.sha ?? NEW.commit;
  write(root, "shared/src-tauri/tauri.conf.json", "{}");
  write(root, "shared/src-tauri/src/main.rs", "use ks_utility::app_update;\nfn main() {}\n");
  write(root, "shared/package.json", `{"dependencies": {"ks-utility": "git+https://github.com/kslabs-apps/ks-utility.git#${o.npmRef ?? tag}"}}`);
  if (o.npmLock !== false) {
    write(root, "shared/package-lock.json", `{"packages": {"": {"dependencies": {"ks-utility": "git+https://github.com/kslabs-apps/ks-utility.git#${o.npmRef ?? tag}"}}, "node_modules/ks-utility": {"resolved": "git+ssh://git@github.com/kslabs-apps/ks-utility.git#${o.lockSha ?? sha}"}}}`);
  }
  write(root, "shared/src-tauri/Cargo.toml", `[package]\nname = "a"\nversion = "0.0.0"\n[dependencies]\n${o.cargoDecl ?? `ks-utility = { git = "https://github.com/kslabs-apps/ks-utility", tag = "${tag}", features = ["signed-update"] }`}\n`);
  if (o.engine !== false) write(root, "shared/src-tauri/engine/Cargo.toml", `[package]\nname = "e"\nversion = "0.0.0"\n[dependencies]\nks-utility = { git = "https://github.com/kslabs-apps/ks-utility", tag = "${o.engineTag ?? tag}" }\n`);
  if (o.cargoLock !== false) write(root, "shared/src-tauri/Cargo.lock", `[[package]]\nname = "ks-utility"\nversion = "0.0.0"\nsource = "git+https://github.com/kslabs-apps/ks-utility?tag=${o.cargoLockTag ?? tag}#${o.cargoLockSha ?? sha}"\n`);
  return root;
}
const run = (root: string, newest: { tag: string; commit: string } | null = NEW, extra: Record<string, unknown> = {}) => suiteCheck(root, { newest, langTool, ...extra }) as string[];
const pins = (problems: string[]) => problems.join(" | ");

/** A Kotlin app: settings.gradle.kts, .gitmodules and a committed gitlink at `sha`. */
function kotlin(sha: string | null, opts: { gitmodules?: boolean; settings?: boolean } = {}): string {
  const root = base();
  if (opts.settings !== false) write(root, "settings.gradle.kts", 'rootProject.name = "x"\nincludeBuild("ks-utility/kotlin")\n');
  if (opts.gitmodules !== false) write(root, ".gitmodules", '[submodule "ks-utility"]\n\tpath = ks-utility\n\turl = https://github.com/kslabs-apps/ks-utility.git\n');
  git(root, "init", "-q");
  if (sha) git(root, "update-index", "--add", "--cacheinfo", `160000,${sha},ks-utility`);
  git(root, "add", "-A", "--", ".", ":!ks-utility"); // `add -A` would drop a link whose folder is not there
  git(root, "commit", "-q", "-m", "pin");
  return root;
}

// issue: KU-050
test("Tauri: a complete, current app passes", () => {
  assert.deepEqual(run(tauri()), []);
});

// issue: KU-050
test("Tauri: missing declarations are refused, not skipped", () => {
  const noNpm = tauri();
  write(noNpm, "shared/package.json", '{"dependencies": {}}');
  assert.match(pins(run(noNpm)), /no package\.json depends on ks-utility/);
  const noCargo = tauri({ cargoDecl: "serde = \"1\"", engine: false });
  assert.match(pins(run(noCargo)), /Rust code uses ks_utility but no Cargo\.toml depends on ks-utility/);
  const none = base();
  write(none, "shared/src-tauri/tauri.conf.json", "{}");
  const p = run(none);
  assert.match(pins(p), /no package\.json depends on ks-utility/);
  const unknown = base();
  assert.match(pins(run(unknown)), /pin cannot be checked: no settings\.gradle\.kts/);
  assert.deepEqual(run(unknown, null), [], "without a newest tag nothing is checked (a local run)");
});

// issue: KU-050
test("Tauri: declarations that disagree, in the engine crate too, are a conflict", () => {
  const p = pins(run(tauri({ engineTag: OLD.tag })));
  assert.match(p, /shared\/src-tauri\/engine\/Cargo\.toml pins ks-utility v0\.29\.0, not the newest tag v0\.30\.0 \(STALE/);
  assert.match(p, /ks-utility pins CONFLICT/);
  assert.match(pins(run(tauri({ npmRef: OLD.tag }))), /shared\/package\.json pins ks-utility v0\.29\.0/);
});

// issue: KU-050
test("Tauri: a stale production pin, a branch, a path and an untagged form are refused", () => {
  assert.match(pins(run(tauri({ tag: OLD.tag, sha: OLD.commit }))), /pins ks-utility v0\.29\.0, not the newest tag v0\.30\.0/);
  assert.match(pins(run(tauri({ npmRef: "main" }))), /package\.json pins ks-utility branch main/);
  assert.match(pins(run(tauri({ cargoDecl: 'ks-utility = { git = "https://github.com/kslabs-apps/ks-utility", branch = "dev" }' }))), /Cargo\.toml pins ks-utility branch dev/);
  assert.match(pins(run(tauri({ cargoDecl: 'ks-utility = { git = "https://github.com/kslabs-apps/ks-utility" }' }))), /branch the default branch/);
  assert.match(pins(run(tauri({ cargoDecl: 'ks-utility = { path = "../../ks-utility" }' }))), /not a git tag of ks-utility/);
  const file = tauri();
  write(file, "shared/package.json", '{"dependencies": {"ks-utility": "file:../ks-utility"}}');
  assert.match(pins(run(file)), /pins ks-utility as "file:\.\.\/ks-utility"/);
  const nohash = tauri();
  write(nohash, "shared/package.json", '{"dependencies": {"ks-utility": "git+https://github.com/kslabs-apps/ks-utility.git"}}');
  assert.match(pins(run(nohash)), /not a git tag of ks-utility/);
});

// issue: KU-050
test("Tauri: the lock files must exist and resolve the pinned commit", () => {
  assert.match(pins(run(tauri({ npmLock: false }))), /package-lock\.json is MISSING/);
  assert.match(pins(run(tauri({ cargoLock: false }))), /Cargo\.lock is MISSING/);
  assert.match(pins(run(tauri({ lockSha: OLD.commit }))), /package-lock\.json resolves ks-utility aaaaaaa, not v0\.30\.0 \(ddddddd\): STALE lock file/);
  assert.match(pins(run(tauri({ cargoLockSha: OLD.commit }))), /Cargo\.lock resolves ks-utility aaaaaaa, not v0\.30\.0 \(ddddddd\): STALE lock file/);
  assert.match(pins(run(tauri({ cargoLockTag: OLD.tag }))), /Cargo\.lock records ks-utility v0\.29\.0, shared\/src-tauri\/Cargo\.toml pins v0\.30\.0: CONFLICT/);
  const noEntry = tauri();
  write(noEntry, "shared/src-tauri/Cargo.lock", "[[package]]\nname = \"serde\"\n");
  assert.match(pins(run(noEntry)), /Cargo\.lock does not resolve ks-utility/);
  const lockRef = tauri();
  write(lockRef, "shared/package-lock.json", `{"packages": {"": {"dependencies": {"ks-utility": "git+https://github.com/kslabs-apps/ks-utility.git#v0.29.0"}}, "node_modules/ks-utility": {"resolved": "git+ssh://git@github.com/kslabs-apps/ks-utility.git#${NEW.commit}"}}}`);
  assert.match(pins(run(lockRef)), /package-lock\.json records ks-utility v0\.29\.0, shared\/package\.json pins v0\.30\.0: CONFLICT/);
});

// issue: KU-050
test("Tauri: a dev commit is accepted only in a DEV build given that commit, with locks on the same commit", () => {
  const dev = () => tauri({ npmRef: DEV, cargoDecl: `ks-utility = { git = "https://github.com/kslabs-apps/ks-utility", rev = "${DEV.slice(0, 7)}" }`, engineTag: DEV, sha: DEV, cargoLockTag: DEV.slice(0, 7) });
  const root = dev();
  write(root, "shared/src-tauri/engine/Cargo.toml", `[package]\nname = "e"\nversion = "0.0.0"\n[dependencies]\nks-utility = { git = "https://github.com/kslabs-apps/ks-utility", rev = "${DEV.slice(0, 7)}" }\n`);
  assert.match(pins(run(root)), /only a DEV build may pin a commit, and only one of ks-utility's main/);
  assert.match(pins(run(root, NEW, { allowDev: true })), /only a DEV build/, "a rehearsal without the dev commit");
  assert.match(pins(run(root, NEW, { devCommit: DEV })), /only a DEV build/, "the dev commit counts only in a rehearsal");
  assert.deepEqual(run(root, NEW, { allowDev: true, devCommit: DEV }), []);
  // the locks must resolve that commit
  write(root, "shared/src-tauri/Cargo.lock", `[[package]]\nname = "ks-utility"\nsource = "git+https://github.com/kslabs-apps/ks-utility?rev=${DEV.slice(0, 7)}#${NEW.commit}"\n`);
  assert.match(pins(run(root, NEW, { allowDev: true, devCommit: DEV })), /Cargo\.lock resolves ks-utility ddddddd, not eeeeeee.* STALE lock file/);
  // a different dev commit than the build's
  assert.match(pins(run(dev(), NEW, { allowDev: true, devCommit: "f".repeat(40) })), /only a DEV build/);
});

// issue: KU-050
test("Kotlin: the committed link is the newest tag's commit", () => {
  assert.deepEqual(run(kotlin(NEW.commit)), []);
  assert.match(pins(run(kotlin(OLD.commit))), /the ks-utility submodule pins ks-utility aaaaaaa, not the newest tag v0\.30\.0/);
});

// issue: KU-050
test("Kotlin: a missing submodule, a missing link and a copy of the files are refused", () => {
  assert.match(pins(run(kotlin(NEW.commit, { gitmodules: false }))), /\.gitmodules has no submodule at path ks-utility/);
  assert.match(pins(run(kotlin(null))), /MISSING, the committed tree has no ks-utility entry/);
  const copy = base();
  write(copy, "settings.gradle.kts", "x");
  write(copy, ".gitmodules", '[submodule "ks-utility"]\n\tpath = ks-utility\n\turl = https://github.com/kslabs-apps/ks-utility.git\n');
  write(copy, "ks-utility/README.md", "a copy");
  git(copy, "init", "-q"); git(copy, "add", "-A", "-f"); git(copy, "commit", "-q", "-m", "copy");
  assert.match(pins(run(copy)), /a folder of files in the committed tree, not a submodule link/);
  const notGit = base();
  write(notGit, "settings.gradle.kts", "x");
  write(notGit, ".gitmodules", '[submodule "ks-utility"]\n\tpath = ks-utility\n');
  assert.match(pins(run(notGit)), /cannot be read \(not a git checkout\)/);
});

// issue: KU-050
test("Kotlin: a dev commit is accepted only in a DEV build given that commit", () => {
  const root = kotlin(DEV);
  assert.match(pins(run(root)), /pins ks-utility eeeeeee, not the newest tag/);
  assert.match(pins(run(root, NEW, { allowDev: true })), /not the newest tag/);
  assert.match(pins(run(root, NEW, { devCommit: DEV })), /not the newest tag/);
  assert.deepEqual(run(root, NEW, { allowDev: true, devCommit: DEV }), []);
});

// issue: KU-050
test("Kotlin: the checked-out submodule must be the committed commit, and must exist when required", () => {
  const lib = mkdtempSync(join(tmpdir(), "ks-lib-"));
  git(lib, "init", "-q", "-b", "main");
  write(lib, "a.txt", "1"); git(lib, "add", "."); git(lib, "commit", "-q", "-m", "one");
  const one = git(lib, "rev-parse", "HEAD");
  write(lib, "a.txt", "2"); git(lib, "commit", "-q", "-am", "two");
  const two = git(lib, "rev-parse", "HEAD");
  const root = base();
  write(root, "settings.gradle.kts", "x");
  git(root, "init", "-q");
  git(root, "submodule", "add", "-q", lib, "ks-utility");
  git(join(root, "ks-utility"), "checkout", "-q", two);
  git(root, "add", "-A"); git(root, "commit", "-q", "-m", "pin two");
  const newest = { tag: "v0.30.0", commit: two };
  assert.deepEqual(run(root, newest, { requireSubmodule: true }), [], "checked out at the recorded commit");
  git(join(root, "ks-utility"), "checkout", "-q", one);
  assert.match(pins(run(root, newest)), /DRIFT, the checkout is [0-9a-f]{7} but the repository records [0-9a-f]{7}/);
  git(join(root, "ks-utility"), "checkout", "-q", two);
  // the same commit with the submodule not checked out
  const bare = mkdtempSync(join(tmpdir(), "ks-bare-"));
  git(bare, "clone", "-q", root, "clone");
  const clone = join(bare, "clone");
  assert.deepEqual(run(clone, newest), [], "not required: a job that does not check out submodules");
  assert.match(pins(run(clone, newest, { requireSubmodule: true })), /UNINITIALIZED, ks-utility is not checked out/);
});

// issue: KU-079
test("a workspace member finds the lock file above it, also when the check runs on \".\" as a release does", () => {
  const root = tauri(), missing = tauri({ cargoLock: false }), before = process.cwd();
  assert.deepEqual(run(root), []);
  try {
    process.chdir(root);
    assert.deepEqual(run("."), []);
    process.chdir(missing);
    assert.match(pins(run(".")), /shared\/src-tauri\/Cargo\.toml pins ks-utility but Cargo\.lock is MISSING/);
  } finally { process.chdir(before); }
});

// issue: KU-050
test("the readers: declarations and lock resolutions", () => {
  assert.deepEqual(npmDeclarations('{"dependencies": {"ks-utility": "git+https://github.com/kslabs-apps/ks-utility.git#v0.30.0"}, "devDependencies": {"x": "1"}}'), [{ ref: "v0.30.0", kind: "tag" }]);
  assert.deepEqual(npmDeclarations('{"dependencies": {"ks-utility": "github:kslabs-apps/ks-utility#abcdef1"}}'), [{ ref: "abcdef1", kind: "rev" }]);
  assert.equal(npmDeclarations("not json"), null);
  assert.deepEqual(cargoDeclarations('[dependencies]\nks-utility = { git = "https://github.com/kslabs-apps/ks-utility", tag = "v0.30.0" }\n'), [{ ref: "v0.30.0", kind: "tag" }]);
  assert.deepEqual(cargoDeclarations('[dependencies.ks-utility]\ngit = "https://github.com/kslabs-apps/ks-utility"\nrev = "abcdef1"\n'), [{ ref: "abcdef1", kind: "rev" }]);
  assert.deepEqual(cargoDeclarations('[dependencies]\nks_utility = { package = "ks-utility", git = "https://github.com/kslabs-apps/ks-utility", tag = "v0.30.0" }\n'), [{ ref: "v0.30.0", kind: "tag" }]);
  assert.deepEqual(cargoDeclarations('[dependencies]\nserde = "1"\n'), []);
  assert.deepEqual(cargoLockResolutions(`source = "git+https://github.com/kslabs-apps/ks-utility?tag=v0.30.0#${NEW.commit}"`), [{ ref: "v0.30.0", sha: NEW.commit }]);
  assert.deepEqual(npmLockResolutions(`"resolved": "git+ssh://git@github.com/kslabs-apps/ks-utility.git#${NEW.commit}"`).shas, [NEW.commit]);
  assert.deepEqual(npmDeclarations('{"dependencies": {"ks-utility": "git+https://github.com/kslabs-apps/ks-core.git#v0.34.1"}}'), [{ ref: "v0.34.1", kind: "tag" }]);
  assert.deepEqual(cargoLockResolutions(`source = "git+https://github.com/kslabs-apps/ks-core?tag=v0.34.1#${NEW.commit}"`), [{ ref: "v0.34.1", sha: NEW.commit }]);
  assert.deepEqual(npmLockResolutions(`"resolved": "git+ssh://git@github.com/kslabs-apps/ks-core.git#${NEW.commit}"`).shas, [NEW.commit]);
});

// issue: KU-050
test("Cargo: workspace = true / .workspace = true resolves against nearest ancestor [workspace.dependencies] and ks-file-index is checked", () => {
  const root = base();
  write(root, "package.json", `{"dependencies": {"ks-utility": "git+https://github.com/kslabs-apps/ks-core.git#${NEW.tag}"}}`);
  write(root, "package-lock.json", `{"packages": {"": {"dependencies": {"ks-utility": "git+https://github.com/kslabs-apps/ks-core.git#${NEW.tag}"}}, "node_modules/ks-utility": {"resolved": "git+ssh://git@github.com/kslabs-apps/ks-core.git#${NEW.commit}"}}}`);
  write(root, "Cargo.toml", `[workspace]\nmembers = [".", "crates/a", "crates/b"]\n[workspace.dependencies]\nks-utility = { git = "https://github.com/kslabs-apps/ks-core", tag = "${NEW.tag}", default-features = false }\nks-file-index = { git = "https://github.com/kslabs-apps/ks-core", tag = "${NEW.tag}" }\n[dependencies]\nks-utility = { workspace = true, features = ["app-update"] }\n`);
  write(root, "crates/a/Cargo.toml", `[package]\nname = "a"\nversion = "0.0.0"\n[dependencies]\nks-utility.workspace = true\n`);
  write(root, "crates/b/Cargo.toml", `[package]\nname = "b"\nversion = "0.0.0"\n[dependencies]\nks-file-index.workspace = true\n`);
  write(root, "Cargo.lock", `[[package]]\nname = "ks-utility"\nversion = "0.0.0"\nsource = "git+https://github.com/kslabs-apps/ks-core?tag=${NEW.tag}#${NEW.commit}"\n\n[[package]]\nname = "ks-file-index"\nversion = "0.0.0"\nsource = "git+https://github.com/kslabs-apps/ks-core?tag=${NEW.tag}#${NEW.commit}"\n`);
  write(root, "src/main.rs", "use ks_utility::app_update;\nfn main() {}\n");
  assert.deepEqual(run(root), []);

  // Missing ancestor [workspace.dependencies] entry must fail clearly.
  const orphan = base();
  write(orphan, "package.json", `{"dependencies": {"ks-utility": "git+https://github.com/kslabs-apps/ks-core.git#${NEW.tag}"}}`);
  write(orphan, "package-lock.json", `{"packages": {"": {"dependencies": {"ks-utility": "git+https://github.com/kslabs-apps/ks-core.git#${NEW.tag}"}}, "node_modules/ks-utility": {"resolved": "git+ssh://git@github.com/kslabs-apps/ks-core.git#${NEW.commit}"}}}`);
  write(orphan, "Cargo.toml", `[workspace]\nmembers = ["crates/a"]\n`);
  write(orphan, "crates/a/Cargo.toml", `[package]\nname = "a"\nversion = "0.0.0"\n[dependencies]\nks-utility.workspace = true\n`);
  assert.match(pins(run(orphan)), /crates\/a\/Cargo\.toml declares ks-utility with workspace = true, but no ancestor \[workspace\.dependencies\] pins it/);

  // Stale ks-file-index tag in [workspace.dependencies] must be flagged alongside CONFLICT.
  const staleIdx = base();
  write(staleIdx, "package.json", `{"dependencies": {"ks-utility": "git+https://github.com/kslabs-apps/ks-core.git#${NEW.tag}"}}`);
  write(staleIdx, "package-lock.json", `{"packages": {"": {"dependencies": {"ks-utility": "git+https://github.com/kslabs-apps/ks-core.git#${NEW.tag}"}}, "node_modules/ks-utility": {"resolved": "git+ssh://git@github.com/kslabs-apps/ks-core.git#${NEW.commit}"}}}`);
  write(staleIdx, "Cargo.toml", `[workspace]\nmembers = ["crates/b"]\n[workspace.dependencies]\nks-utility = { git = "https://github.com/kslabs-apps/ks-core", tag = "${NEW.tag}" }\nks-file-index = { git = "https://github.com/kslabs-apps/ks-core", tag = "${OLD.tag}" }\n`);
  write(staleIdx, "crates/b/Cargo.toml", `[package]\nname = "b"\nversion = "0.0.0"\n[dependencies]\nks-file-index.workspace = true\n`);
  write(staleIdx, "Cargo.lock", `[[package]]\nname = "ks-utility"\nsource = "git+https://github.com/kslabs-apps/ks-core?tag=${NEW.tag}#${NEW.commit}"\n\n[[package]]\nname = "ks-file-index"\nsource = "git+https://github.com/kslabs-apps/ks-core?tag=${OLD.tag}#${OLD.commit}"\n`);
  const staleOut = pins(run(staleIdx));
  assert.match(staleOut, /pins ks-file-index v0\.29\.0, not the newest tag v0\.30\.0/);
  assert.match(staleOut, /CONFLICT/);

  // Missing ks-file-index resolution in Cargo.lock must be flagged.
  const missingLock = base();
  write(missingLock, "package.json", `{"dependencies": {"ks-utility": "git+https://github.com/kslabs-apps/ks-core.git#${NEW.tag}"}}`);
  write(missingLock, "package-lock.json", `{"packages": {"": {"dependencies": {"ks-utility": "git+https://github.com/kslabs-apps/ks-core.git#${NEW.tag}"}}, "node_modules/ks-utility": {"resolved": "git+ssh://git@github.com/kslabs-apps/ks-core.git#${NEW.commit}"}}}`);
  write(missingLock, "Cargo.toml", `[workspace.dependencies]\nks-utility = { git = "https://github.com/kslabs-apps/ks-core", tag = "${NEW.tag}" }\nks-file-index = { git = "https://github.com/kslabs-apps/ks-core", tag = "${NEW.tag}" }\n`);
  write(missingLock, "Cargo.lock", `[[package]]\nname = "ks-utility"\nsource = "git+https://github.com/kslabs-apps/ks-core?tag=${NEW.tag}#${NEW.commit}"\n`);
  assert.match(pins(run(missingLock)), /Cargo\.lock does not resolve ks-file-index \(MISSING\)/);

  // Arbitrary crate pointing at ks-core git URL is recognized too.
  assert.deepEqual(
    cargoDeclarations('[workspace.dependencies]\nks-other = { git = "https://github.com/kslabs-apps/ks-core", tag = "v0.30.0" }\n'),
    [{ ref: "v0.30.0", kind: "tag" }],
  );
  assert.deepEqual(
    cargoDeclarations('[dependencies]\nks-utility = { workspace = true, features = ["app-update"] }\nks-file-index.workspace = true\n'),
    [{ ref: "workspace = true", kind: "workspace" }, { ref: "workspace = true", kind: "workspace" }],
  );
});
