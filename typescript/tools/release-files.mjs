// The files of a release that was built on an own computer (specs/own-build.md): their checksums,
// the commit status that pins them to a tree, the draft release that holds them, and the check of
// all three before publishing. Used by release-build.mjs. Node's standard library, git and gh.

import { execFileSync } from "node:child_process";
import { createHash } from "node:crypto";
import { closeSync, existsSync, lstatSync, mkdirSync, openSync, readFileSync, readdirSync, writeFileSync } from "node:fs";
import { basename, dirname, join, resolve } from "node:path";
import { extractTreeSha, hasExactPlatformPass } from "./check-release-proofs.mjs";
import { GIT_OID_FULL_LOWER } from "./git-oid.mjs";
import { assetProblems, parseSums } from "./release-verify.mjs";

export const RELEASE_FILES_CONTEXT = "release-files";
export const DEVICE_ROUND_CONTEXT = "device-round";
export const HEX_64 = /^[0-9a-f]{64}$/;
export { GIT_OID_FULL, GIT_OID_PREFIX } from "./git-oid.mjs";
export const IGNORED_META_FILES = new Set(["SHA256SUMS", "SHA256SUMS.sig", "files-sha256"]);

export const normalizeHex = (value) => (value ?? "").replace(/[:\s]/g, "").toLowerCase();

export const sha256Bytes = (bytes) => createHash("sha256").update(bytes).digest("hex");

export const sha256File = (filePath) => sha256Bytes(readFileSync(filePath));

/** Canonical `<hex>  <filename>\n` sorted deterministically (LC_ALL=C code-unit order). */
export function buildSumsText(filesDir) {
  const names = readdirSync(filesDir)
    .filter((f) => !IGNORED_META_FILES.has(f))
    .sort((a, b) => (a < b ? -1 : a > b ? 1 : 0));
  if (names.length === 0) throw new Error(`no release files found in ${filesDir}`);
  return `${names.map((f) => `${sha256File(join(filesDir, f))}  ${f}`).join("\n")}\n`;
}

/** SHA-256 of the canonical SHA256SUMS text (pinned in the `release-files` status). */
export const computeFilesDigest = (sumsText) => sha256Bytes(Buffer.from(sumsText, "utf8"));

/** Writes `SHA256SUMS` and `files-sha256` into `metaDir`, returning `{ sumsText, filesSha256 }`. */
export function writeChecksums(filesDir, metaDir) {
  mkdirSync(metaDir, { recursive: true });
  const sumsText = buildSumsText(filesDir);
  const filesSha256 = computeFilesDigest(sumsText);
  writeFileSync(join(metaDir, "SHA256SUMS"), sumsText, "utf8");
  writeFileSync(join(metaDir, "files-sha256"), `${filesSha256}\n`, "utf8");
  return { sumsText, filesSha256 };
}

/** Verifies every file in `filesDir` against `sumsText` and `expectedFilesSha256`. */
export function verifyOwnBuildFiles(filesDir, sumsText, expectedFilesSha256 = "", requiredNames = []) {
  const problems = [];
  if (!sumsText || !sumsText.trim()) {
    return ["SHA256SUMS is empty or missing"];
  }
  const actualDigest = computeFilesDigest(sumsText);
  if (expectedFilesSha256) {
    const want = normalizeHex(expectedFilesSha256);
    if (!HEX_64.test(want)) problems.push(`invalid expected files-sha256: ${expectedFilesSha256}`);
    else if (actualDigest !== want) {
      problems.push(`files-sha256 mismatch: SHA256SUMS digest is ${actualDigest}, expected ${want}`);
    }
  }
  const sums = parseSums(sumsText);
  if (sums.size === 0) {
    problems.push("SHA256SUMS lists no valid file entries");
    return problems;
  }
  for (const req of requiredNames) {
    if (!sums.has(req)) {
      problems.push(`missing required release file in SHA256SUMS: ${req}`);
    }
  }
  const present = existsSync(filesDir)
    ? readdirSync(filesDir).filter((f) => !IGNORED_META_FILES.has(f))
    : [];
  for (const name of present) {
    if (!sums.has(name)) {
      problems.push(`unexpected file not listed in SHA256SUMS: ${name}`);
      continue;
    }
    const got = sha256File(join(filesDir, name));
    if (got !== sums.get(name)) {
      problems.push(`tampered file ${name}: got ${got}, expected ${sums.get(name)}`);
    }
  }
  for (const name of sums.keys()) {
    if (!present.includes(name)) {
      problems.push(`missing file listed in SHA256SUMS: ${name}`);
    }
  }
  return problems;
}

/** Formats the `release-files` commit status description (123 chars for SHA-1, 133 chars for SHA-256 — both fit GitHub's 140-char limit). */
export function formatReleaseFilesDescription(treeSha, filesSha256) {
  const tree = normalizeHex(treeSha);
  const files = normalizeHex(filesSha256);
  if (!GIT_OID_FULL_LOWER.test(tree)) throw new Error(`invalid tree SHA: ${treeSha}`);
  if (!HEX_64.test(files)) throw new Error(`invalid files-sha256: ${filesSha256}`);
  const desc = tree.length === 64 ? `t=${tree} f=${files}` : `tree=${tree} files-sha256=${files}`;
  if (desc.length > 140) throw new Error(`status description exceeds 140 characters (${desc.length})`);
  return desc;
}

/** Strictly parses `tree=<40|64hex> files-sha256=<64hex>` or compact `t=<64hex> f=<64hex>` from a `release-files` status description. */
export function parseReleaseFilesDescription(description) {
  const tokens = String(description || "").trim().split(/\s+/).filter(Boolean);
  const treeMatches = tokens.filter((t) => t.startsWith("tree=") || t.startsWith("t="));
  const fileMatches = tokens.filter((t) => t.startsWith("files-sha256=") || t.startsWith("f="));
  if (treeMatches.length !== 1 || fileMatches.length !== 1) return null;
  const tree = treeMatches[0].slice(treeMatches[0].indexOf("=") + 1).toLowerCase();
  const filesSha256 = fileMatches[0].slice(fileMatches[0].indexOf("=") + 1).toLowerCase();
  if (!GIT_OID_FULL_LOWER.test(tree) || !HEX_64.test(filesSha256)) return null;
  return { tree, filesSha256 };
}

/**
 * Walks `targetSha` and its parents that share the exact same git tree (max 50 commits),
 * so a merge commit with the same tree finds the `release-files` status posted on the FINAL commit.
 */
export function findSameTreeCommits(targetSha, repoDir = process.cwd(), exec = execFileSync) {
  const start = exec("git", ["-C", repoDir, "rev-parse", targetSha], {
    encoding: "utf8",
    stdio: ["ignore", "pipe", "pipe"],
  }).trim().toLowerCase();
  const targetTree = exec("git", ["-C", repoDir, "rev-parse", `${start}^{tree}`], {
    encoding: "utf8",
    stdio: ["ignore", "pipe", "pipe"],
  }).trim().toLowerCase();

  const seen = new Set([start]);
  const queue = [start];
  const candidateShas = [start];
  while (queue.length > 0 && candidateShas.length < 50) {
    const cur = queue.shift();
    const line = exec("git", ["-C", repoDir, "rev-list", "--parents", "-n", "1", cur], {
      encoding: "utf8",
      stdio: ["ignore", "pipe", "pipe"],
    }).trim();
    const parts = line.split(/\s+/).filter(Boolean);
    for (const parent of parts.slice(1)) {
      const p = parent.toLowerCase();
      if (seen.has(p)) continue;
      seen.add(p);
      const pTree = exec("git", ["-C", repoDir, "rev-parse", `${p}^{tree}`], {
        encoding: "utf8",
        stdio: ["ignore", "pipe", "pipe"],
      }).trim().toLowerCase();
      if (pTree === targetTree) {
        candidateShas.push(p);
        queue.push(p);
      }
    }
  }
  return { targetSha: start, targetTree, candidateShas };
}

/**
 * Mandatory check for the `release-files` commit status on `targetSha` or a same-tree parent.
 * A parent is asked only when `targetSha` has no such status. Missing status always fails.
 */
export function evaluateReleaseFilesStatus({
  statusesBySha,
  candidateShas,
  targetSha,
  targetTree,
  expectedFilesSha256,
}) {
  const wantTree = normalizeHex(targetTree);
  const wantFiles = normalizeHex(expectedFilesSha256);
  if (!GIT_OID_FULL_LOWER.test(wantTree)) return { ok: false, reason: `invalid target tree SHA: ${targetTree}` };
  if (!HEX_64.test(wantFiles)) return { ok: false, reason: `invalid expected files-sha256: ${expectedFilesSha256}` };

  const order = [...new Set((candidateShas || [targetSha]).filter(Boolean))];
  const reasons = [];

  for (const sha of order) {
    const list = Array.isArray(statusesBySha?.[sha]) ? statusesBySha[sha] : [];
    const latest = list.find((s) => s && s.context === RELEASE_FILES_CONTEXT);
    if (!latest) continue;

    const parsed = parseReleaseFilesDescription(latest.description);
    const wrong = latest.state !== "success" ? `state is "${latest.state}" on ${sha}`
      : !parsed ? `invalid ${RELEASE_FILES_CONTEXT} description on ${sha}: "${latest.description ?? ""}"`
      : parsed.tree !== wantTree ? `tree=${parsed.tree} on ${sha} != target tree ${wantTree}`
      : parsed.filesSha256 !== wantFiles ? `files-sha256=${parsed.filesSha256} on ${sha} != draft files-sha256 ${wantFiles}`
      : null;
    if (!wrong) return { ok: true, sha, tree: parsed.tree, filesSha256: parsed.filesSha256, description: latest.description };
    // What the commit itself says is the last word: a parent with the same tree may name an older build.
    if (sha === targetSha) return { ok: false, reason: `${RELEASE_FILES_CONTEXT} on the target commit: ${wrong}` };
    reasons.push(wrong);
  }

  return {
    ok: false,
    reason: reasons.length > 0
      ? reasons.join("; ")
      : `missing ${RELEASE_FILES_CONTEXT} commit status on ${targetSha} or same-tree parents`,
  };
}

/**
 * Verifies local files against `SHA256SUMS` + `files-sha256`, then posts the mandatory
 * `release-files` commit status (`tree=<40> files-sha256=<64>`) to GitHub.
 */
export function recordReleaseFilesStatus({
  repo,
  commit,
  treeSha = "",
  filesDir,
  metaDir,
  repoDir = process.cwd(),
  exec = execFileSync,
}) {
  const sumsPath = join(metaDir, "SHA256SUMS");
  const digestPath = join(metaDir, "files-sha256");
  if (!existsSync(sumsPath)) throw new Error(`missing SHA256SUMS in ${metaDir}`);
  if (!existsSync(digestPath)) throw new Error(`missing files-sha256 in ${metaDir}`);
  const sumsText = readFileSync(sumsPath, "utf8");
  const filesSha256 = normalizeHex(readFileSync(digestPath, "utf8"));
  const problems = verifyOwnBuildFiles(filesDir, sumsText, filesSha256);
  if (problems.length > 0) throw new Error(`refusing to post ${RELEASE_FILES_CONTEXT}: ${problems.join("; ")}`);

  const fullCommit = exec("git", ["-C", repoDir, "rev-parse", commit], {
    encoding: "utf8",
    stdio: ["ignore", "pipe", "pipe"],
  }).trim().toLowerCase();
  const fullTree = treeSha
    ? normalizeHex(treeSha)
    : exec("git", ["-C", repoDir, "rev-parse", `${fullCommit}^{tree}`], {
        encoding: "utf8",
        stdio: ["ignore", "pipe", "pipe"],
      }).trim().toLowerCase();

  const description = formatReleaseFilesDescription(fullTree, filesSha256);
  exec(
    "gh",
    [
      "api",
      "--method", "POST",
      `repos/${repo}/statuses/${fullCommit}`,
      "-f", "state=success",
      "-f", `context=${RELEASE_FILES_CONTEXT}`,
      "-f", `description=${description}`,
    ],
    { encoding: "utf8", stdio: ["ignore", "pipe", "pipe"] },
  );
  return { repo, commit: fullCommit, tree: fullTree, filesSha256, description };
}

/**
 * Verifies a downloaded draft release directory (`SHA256SUMS`, `files-sha256`, required installers,
 * `requiredNames`; and mandatory `release-files` commit status on `sha` or its same-tree parents when `repo && sha`).
 */
export function verifyDraftDir({
  requiredNames,
  filesDir,
  expectedFilesSha256 = "",
  repo = "",
  sha = "",
  repoDir = process.cwd(),
  exec = execFileSync,
}) {
  const sumsPath = join(filesDir, "SHA256SUMS");
  const digestPath = join(filesDir, "files-sha256");
  if (!existsSync(sumsPath)) return { ok: false, problems: [`missing SHA256SUMS in ${filesDir}`] };
  if (!existsSync(digestPath)) return { ok: false, problems: [`missing files-sha256 in ${filesDir}`] };

  const sumsText = readFileSync(sumsPath, "utf8");
  const draftDigest = normalizeHex(readFileSync(digestPath, "utf8"));
  const problems = verifyOwnBuildFiles(filesDir, sumsText, draftDigest, requiredNames);

  if (expectedFilesSha256) {
    const want = normalizeHex(expectedFilesSha256);
    if (!HEX_64.test(want)) problems.push(`invalid expected files-sha256: ${expectedFilesSha256}`);
    else if (draftDigest !== want) {
      problems.push(`draft files-sha256 (${draftDigest}) != expected (${want})`);
    }
  }

  if (repo && sha) {
    try {
      const { targetSha, targetTree, candidateShas } = findSameTreeCommits(sha, repoDir, exec);
      const statusesBySha = {};
      for (const cand of candidateShas) {
        const raw = exec("gh", ["api", `repos/${repo}/commits/${cand}/statuses?per_page=50`], {
          encoding: "utf8",
          stdio: ["ignore", "pipe", "pipe"],
        });
        statusesBySha[cand] = JSON.parse(raw);
      }
      const statusCheck = evaluateReleaseFilesStatus({
        statusesBySha,
        candidateShas,
        targetSha,
        targetTree,
        expectedFilesSha256: draftDigest,
      });
      if (!statusCheck.ok) {
        problems.push(statusCheck.reason);
      }
    } catch (e) {
      problems.push(`failed to check ${RELEASE_FILES_CONTEXT} status for ${repo}@${sha}: ${e.message}`);
    }
  }

  return { ok: problems.length === 0, filesSha256: draftDigest, problems };
}

/**
 * Pre-tag check helper: verifies `device-round` commit status on `commit` (or same-tree parents)
 * carries the exact 40-char `tree=<40hex>` and `<platform>=pass` token for every required platform.
 */
export function checkPreTagDeviceRound({
  repo,
  commit,
  platforms,
  repoDir = process.cwd(),
  exec = execFileSync,
}) {
  if (!Array.isArray(platforms) || platforms.length === 0) {
    return { ok: false, reason: "platforms list is required" };
  }
  const { targetSha, targetTree, candidateShas } = findSameTreeCommits(commit, repoDir, exec);
  for (const sha of candidateShas) {
    const raw = exec("gh", ["api", `repos/${repo}/commits/${sha}/statuses?per_page=50`], {
      encoding: "utf8",
      stdio: ["ignore", "pipe", "pipe"],
    });
    const list = JSON.parse(raw);
    const latest = Array.isArray(list) ? list.find((s) => s && s.context === DEVICE_ROUND_CONTEXT) : null;
    if (!latest) continue;
    if (latest.state !== "success") {
      return { ok: false, reason: `${DEVICE_ROUND_CONTEXT} state is "${latest.state}" on ${sha}` };
    }
    const foundTree = extractTreeSha(latest.description);
    if (foundTree !== targetTree) {
      return { ok: false, reason: `${DEVICE_ROUND_CONTEXT} tree (${foundTree ?? "missing"}) != ${targetTree}` };
    }
    const missing = platforms.filter((p) => !hasExactPlatformPass(latest.description, p));
    if (missing.length > 0) {
      return { ok: false, reason: `missing exact token(s) ${missing.map((p) => `${p}=pass`).join(", ")} on ${sha}` };
    }
    return { ok: true, sha, tree: foundTree, description: latest.description };
  }
  return { ok: false, reason: `no ${DEVICE_ROUND_CONTEXT} commit status found for ${targetSha} (tree ${targetTree})` };
}

// ----- the draft release -----
//
// GitHub lets several drafts have the same tag, and a command that takes the tag picks one of them.
// So a draft is looked for once in the list and is then addressed by its number only.

/** GitHub's API through gh; `body` is sent as JSON. */
function api(exec, args, body) {
  try {
    const out = String(exec("gh", ["api", ...args, ...(body === undefined ? [] : ["--input", "-"])], { encoding: "utf8", input: body === undefined ? undefined : JSON.stringify(body), stdio: ["pipe", "pipe", "pipe"], maxBuffer: 1 << 26 }));
    return out.trim() ? JSON.parse(out) : null;
  } catch (e) { throw new Error(`GitHub: ${String(e.stderr || e.message).trim().split("\n")[0]}`); }
}

/** All releases, drafts too when the token may write contents. */
const listReleases = (repo, exec) => api(exec, ["--paginate", "--slurp", `repos/${repo}/releases?per_page=100`]).flat();

/** The one draft of `tag`, or null. A published release or a second draft stops it. */
export function draftOf(releases, tag) {
  const found = releases.filter((r) => r.tag_name === tag);
  if (found.some((r) => !r.draft)) throw new Error(`${tag} is published already: nothing is changed`);
  if (found.length > 1) throw new Error(`${found.length} drafts have the tag ${tag} (numbers ${found.map((r) => r.id).join(", ")}): delete all but the right one by hand, then run this again`);
  return found[0] ?? null;
}

const releaseId = (metaDir) => {
  const { id } = JSON.parse(readFileSync(join(metaDir, "release.json"), "utf8"));
  if (!Number.isSafeInteger(id) || id <= 0) throw new Error(`release.json names no release: ${id}`);
  return id;
};

/**
 * Uploads files + SHA256SUMS + files-sha256 to a GitHub DRAFT release, in place of an earlier draft.
 * Never passes `--verify-tag` because the draft is created before pushing the tag.
 * Refuses to overwrite an already-published release.
 */
export function uploadDraftRelease({ repo, tag, title, notesFile, filesDir, metaDir, target = "", exec = execFileSync }) {
  const earlier = draftOf(listReleases(repo, exec), tag);
  if (earlier) api(exec, ["-X", "DELETE", `repos/${repo}/releases/${earlier.id}`]);
  const assets = readdirSync(filesDir)
    .filter((f) => !IGNORED_META_FILES.has(f))
    .map((f) => join(filesDir, f));
  assets.push(join(metaDir, "SHA256SUMS"), join(metaDir, "files-sha256"));
  const args = ["release", "create", tag, "--repo", repo, "--draft"];
  if (target) args.push("--target", target);
  args.push("--title", title, "--notes-file", notesFile, ...assets);
  exec("gh", args, { stdio: ["ignore", "pipe", "pipe"] });
  return { repo, tag, draft: true, assetCount: assets.length };
}

/** Brings the draft's files to `filesDir`, and to `metaDir` the draft (release.json) and the published releases (releases.json). */
export function fetchDraft({ repo, tag, filesDir, metaDir, exec = execFileSync }) {
  const releases = listReleases(repo, exec), draft = draftOf(releases, tag);
  if (!draft) throw new Error(`there is no draft release ${tag}: upload it with release-build.mjs upload-draft, then run this again`);
  const release = api(exec, [`repos/${repo}/releases/${draft.id}`]);
  const names = release.assets.map((a) => a.name);
  for (const name of names) if (!/^\w[^/\\]*$/.test(name)) throw new Error(`not a file name: ${name}`);
  for (const dir of [filesDir, metaDir]) mkdirSync(dir, { recursive: true });
  for (const a of release.assets) {
    const file = openSync(join(filesDir, a.name), "w");
    try { exec("gh", ["api", "-H", "Accept: application/octet-stream", `repos/${repo}/releases/assets/${a.id}`], { stdio: ["ignore", file, "inherit"] }); } finally { closeSync(file); }
  }
  writeFileSync(join(metaDir, "release.json"), JSON.stringify(release));
  writeFileSync(join(metaDir, "releases.json"), JSON.stringify(releases.filter((r) => !r.draft)));
  return { id: draft.id, names };
}

/** Puts SHA256SUMS.sig on the verified draft, in place of one from an earlier try. */
export function attachSignature({ repo, metaDir, exec = execFileSync }) {
  const id = releaseId(metaDir), name = "SHA256SUMS.sig";
  const release = api(exec, [`repos/${repo}/releases/${id}`]);
  if (!release.draft) throw new Error(`release ${id} is no longer a draft`);
  for (const a of release.assets.filter((a) => a.name === name)) api(exec, ["-X", "DELETE", `repos/${repo}/releases/assets/${a.id}`]);
  // Files go to a host of their own (GitHub's docs, "Upload a release asset"); gh sends its token there too.
  api(exec, ["-X", "POST", "-H", "Content-Type: application/octet-stream", `https://uploads.github.com/repos/${repo}/releases/${id}/assets?name=${name}`, "--input", join(metaDir, name)]);
  return id;
}

/** What is wrong with the tag: publishing a draft without one would make GitHub create it. */
export function tagProblem(repo, tag, sha, exec = execFileSync) {
  let at;
  try { at = api(exec, [`repos/${repo}/git/ref/tags/${tag}`]).object; } catch (e) { return `the tag ${tag} could not be read (${e.message})`; }
  // An annotated tag is an object of its own, which names the commit.
  for (let i = 0; at.sha !== sha && at.type === "tag" && i < 5; i++) at = api(exec, [`repos/${repo}/git/tags/${at.sha}`]).object;
  return at.sha === sha ? null : `the tag ${tag} points to ${at.sha}, not to the checked commit ${sha}`;
}

/**
 * Publishes the verified draft: still the only one of its tag, still with exactly the verified files and
 * our signature, and the tag on the checked commit `sha`. A plain tag becomes the latest release; a
 * platform's does not (updaters read the list). `metaDir`/notes.md replaces the draft's notes.
 */
export async function publishDraft({ repo, tag, sha, metaDir, exec = execFileSync, wait = () => new Promise((done) => setTimeout(done, 5_000)) }) {
  if (!GIT_OID_FULL_LOWER.test(sha ?? "")) throw new Error(`not a commit: ${sha}`);
  const id = releaseId(metaDir), text = (f) => readFileSync(join(metaDir, f), "utf8");
  // GitHub may need a moment until it states the digest of the new signature.
  for (let tries = 0; ; tries++) {
    const problems = assetProblems(api(exec, [`repos/${repo}/releases/${id}`]), text("SHA256SUMS"), text("SHA256SUMS.sig"));
    if (!problems.length) break;
    if (tries >= 5) throw new Error(problems.join("; "));
    await wait();
  }
  const draft = draftOf(listReleases(repo, exec), tag);
  if (draft?.id !== id) throw new Error(draft ? `the draft of ${tag} is now ${draft.id}, not the verified ${id}` : `the verified draft ${id} no longer has the tag ${tag}`);
  const problem = tagProblem(repo, tag, sha, exec);
  if (problem) throw new Error(problem);
  const notes = existsSync(join(metaDir, "notes.md")) ? text("notes.md") : "";
  // Without tag_name GitHub takes the tag off the release (as gh's own `release edit` notes).
  const done = api(exec, ["-X", "PATCH", `repos/${repo}/releases/${id}`], { tag_name: tag, draft: false, prerelease: false, make_latest: String(/^v\d/.test(tag)), ...(notes ? { body: notes } : {}) });
  if (done?.draft !== false || done.tag_name !== tag) throw new Error(`GitHub answered, but ${tag} (${id}) is not published`);
  return id;
}

/**
 * Verifies every entry in a GitHub Actions run's `referenced_workflows` resolves to the exact
 * same commit SHA (and matches `expectedSha` when given).
 */
export function checkReferencedWorkflows(runData, expectedSha = null) {
  const refs = runData?.referenced_workflows;
  const problems = [];
  if (!Array.isArray(refs) || refs.length === 0) {
    return { ok: false, sha: null, problems: ["referenced_workflows is empty or missing"] };
  }
  const want = expectedSha ? expectedSha.trim().toLowerCase() : null;
  if (want && !GIT_OID_FULL_LOWER.test(want)) {
    return { ok: false, sha: null, problems: [`invalid expected commit SHA: ${expectedSha}`] };
  }
  const seen = new Map();
  for (const entry of refs) {
    const path = entry?.path ?? "(unknown workflow)";
    const sha = (entry?.sha ?? "").trim().toLowerCase();
    if (!GIT_OID_FULL_LOWER.test(sha)) {
      problems.push(`${path}: missing or invalid commit SHA (${entry?.sha ?? "none"})`);
      continue;
    }
    if (!seen.has(sha)) seen.set(sha, []);
    seen.get(sha).push(path);
  }
  const shas = [...seen.keys()];
  if (shas.length > 1) {
    const detail = shas.map((s) => `${s}: [${seen.get(s).join(", ")}]`).join("; ");
    problems.push(`referenced_workflows resolved to multiple commit SHAs: ${detail}`);
  }
  if (want && shas.length > 0 && (shas.length !== 1 || shas[0] !== want)) {
    problems.push(`referenced_workflows SHA mismatch: expected ${want}, got ${shas.join(", ")}`);
  }
  return {
    ok: problems.length === 0,
    sha: shas.length === 1 ? shas[0] : null,
    count: refs.length,
    problems,
  };
}

/**
 * Verifies a local `dist-<sha>` folder against its sibling `meta-<sha>/build-meta.json` and
 * `SHA256SUMS` using the exact 40-char git tree identity of `<commit>` (accepting same-tree
 * PR merge commits and rejecting any 1-byte source/submodule/asset change). Refuses symlinks.
 */
export function verifyDistForTree({
  distDir,
  metaDir = "",
  repoDir = process.cwd(),
  commit = "HEAD",
  variant = "",
  exec = execFileSync,
} = {}) {
  const problems = [];
  if (!distDir || !String(distDir).trim()) return { ok: false, problems: ["distDir is required"] };
  const resolvedDist = resolve(distDir);
  if (!existsSync(resolvedDist)) return { ok: false, problems: [`dist folder not found: ${resolvedDist}`] };
  if (lstatSync(resolvedDist).isSymbolicLink()) return { ok: false, problems: [`dist folder must not be a symlink: ${resolvedDist}`] };

  let resolvedMeta = metaDir ? resolve(metaDir) : "";
  if (!resolvedMeta) {
    const base = basename(resolvedDist);
    if (!base.startsWith("dist-")) return { ok: false, problems: [`cannot infer meta folder from "${base}"; pass --meta`] };
    resolvedMeta = join(dirname(resolvedDist), `meta-${base.slice("dist-".length)}`);
  }
  if (!existsSync(resolvedMeta)) return { ok: false, problems: [`meta folder not found: ${resolvedMeta}`] };
  if (lstatSync(resolvedMeta).isSymbolicLink()) return { ok: false, problems: [`meta folder must not be a symlink: ${resolvedMeta}`] };

  const metaPath = join(resolvedMeta, "build-meta.json");
  const sumsPath = join(resolvedMeta, "SHA256SUMS");
  if (!existsSync(metaPath)) return { ok: false, problems: [`missing build-meta.json in ${resolvedMeta}`] };
  if (!existsSync(sumsPath)) return { ok: false, problems: [`missing SHA256SUMS in ${resolvedMeta}`] };

  let meta;
  try {
    meta = JSON.parse(readFileSync(metaPath, "utf8"));
  } catch (e) {
    return { ok: false, problems: [`invalid build-meta.json: ${e.message}`] };
  }
  if (!GIT_OID_FULL_LOWER.test(meta?.tree ?? "")) {
    problems.push(`build-meta.json has missing or invalid tree SHA (${meta?.tree ?? "none"})`);
  } else {
    let headTree = "";
    try {
      headTree = String(exec("git", ["-C", repoDir, "rev-parse", `${commit}^{tree}`], { encoding: "utf8" })).trim().toLowerCase();
    } catch (e) {
      problems.push(`could not resolve tree SHA for ${commit}: ${e.message}`);
    }
    if (headTree && meta.tree.toLowerCase() !== headTree) {
      problems.push(`dist tree mismatch: build-meta tree=${meta.tree.toLowerCase()} != ${commit} tree=${headTree}`);
    }
  }
  if (variant && meta?.variant !== variant) {
    problems.push(`dist variant mismatch: expected ${variant}, got ${meta?.variant ?? "none"}`);
  }
  const sumsText = readFileSync(sumsPath, "utf8");
  const fileProblems = verifyOwnBuildFiles(resolvedDist, sumsText, meta?.filesSha256 || "");
  problems.push(...fileProblems);
  return {
    ok: problems.length === 0,
    tree: meta?.tree?.toLowerCase() ?? null,
    variant: meta?.variant ?? null,
    filesSha256: normalizeHex(meta?.filesSha256 ?? ""),
    problems,
  };
}
