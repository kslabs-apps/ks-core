// The files of a release that was built on an own computer (specs/own-build.md): their checksums,
// the commit status that pins them to a tree, the draft release that holds them, and the check of
// all three before publishing. Used by release-build.mjs. Node's standard library, git and gh.

import { execFileSync } from "node:child_process";
import { createHash } from "node:crypto";
import { existsSync, mkdirSync, readFileSync, readdirSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { extractTreeSha, hasExactPlatformPass } from "./check-release-proofs.mjs";
import { parseSums } from "./release-verify.mjs";

export const RELEASE_FILES_CONTEXT = "release-files";
export const DEVICE_ROUND_CONTEXT = "device-round";
export const HEX_64 = /^[0-9a-f]{64}$/;
export const HEX_40 = /^[0-9a-f]{40}$/;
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

/** Formats the `release-files` commit status description (123 chars, fits GitHub's 140-char limit). */
export function formatReleaseFilesDescription(treeSha, filesSha256) {
  const tree = normalizeHex(treeSha);
  const files = normalizeHex(filesSha256);
  if (!HEX_40.test(tree)) throw new Error(`invalid tree SHA: ${treeSha}`);
  if (!HEX_64.test(files)) throw new Error(`invalid files-sha256: ${filesSha256}`);
  const desc = `tree=${tree} files-sha256=${files}`;
  if (desc.length > 140) throw new Error(`status description exceeds 140 characters (${desc.length})`);
  return desc;
}

/** Strictly parses `tree=<40hex> files-sha256=<64hex>` from a `release-files` status description. */
export function parseReleaseFilesDescription(description) {
  const tokens = String(description || "").trim().split(/\s+/).filter(Boolean);
  const treeMatches = tokens.filter((t) => t.startsWith("tree="));
  const fileMatches = tokens.filter((t) => t.startsWith("files-sha256="));
  if (treeMatches.length !== 1 || fileMatches.length !== 1) return null;
  const tree = treeMatches[0].slice("tree=".length).toLowerCase();
  const filesSha256 = fileMatches[0].slice("files-sha256=".length).toLowerCase();
  if (!HEX_40.test(tree) || !HEX_64.test(filesSha256)) return null;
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
 * Missing status always fails.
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
  if (!HEX_40.test(wantTree)) return { ok: false, reason: `invalid target tree SHA: ${targetTree}` };
  if (!HEX_64.test(wantFiles)) return { ok: false, reason: `invalid expected files-sha256: ${expectedFilesSha256}` };

  const order = [...new Set((candidateShas || [targetSha]).filter(Boolean))];
  const reasons = [];

  for (const sha of order) {
    const list = Array.isArray(statusesBySha?.[sha]) ? statusesBySha[sha] : [];
    const latest = list.find((s) => s && s.context === RELEASE_FILES_CONTEXT);
    if (!latest) continue;

    if (sha === targetSha && latest.state !== "success") {
      return { ok: false, reason: `${RELEASE_FILES_CONTEXT} state is "${latest.state}" on target commit ${sha}` };
    }
    if (latest.state !== "success") {
      reasons.push(`state is "${latest.state}" on ${sha}`);
      continue;
    }
    const parsed = parseReleaseFilesDescription(latest.description);
    if (!parsed) {
      reasons.push(`invalid ${RELEASE_FILES_CONTEXT} description on ${sha}: "${latest.description ?? ""}"`);
      continue;
    }
    if (parsed.tree !== wantTree) {
      reasons.push(`tree=${parsed.tree} on ${sha} != target tree ${wantTree}`);
      continue;
    }
    if (parsed.filesSha256 !== wantFiles) {
      reasons.push(`files-sha256=${parsed.filesSha256} on ${sha} != draft files-sha256 ${wantFiles}`);
      continue;
    }
    return { ok: true, sha, tree: parsed.tree, filesSha256: parsed.filesSha256, description: latest.description };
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

/**
 * Uploads files + SHA256SUMS + files-sha256 to a GitHub DRAFT release.
 * Never passes `--verify-tag` because the draft is created before pushing the tag.
 * Refuses to overwrite an already-published release.
 */
export function uploadDraftRelease({ repo, tag, title, notesFile, filesDir, metaDir, target = "", exec = execFileSync }) {
  try {
    const isDraft = exec("gh", ["release", "view", tag, "--repo", repo, "--json", "isDraft", "--jq", ".isDraft"], {
      encoding: "utf8",
      stdio: ["ignore", "pipe", "pipe"],
    }).trim();
    if (isDraft === "false") {
      throw new Error(`${tag} is already published on ${repo}; refusing to modify it`);
    }
    if (isDraft === "true") {
      exec("gh", ["release", "delete", tag, "--repo", repo, "--yes"], { stdio: ["ignore", "pipe", "pipe"] });
    }
  } catch (e) {
    if (/already published/.test(e.message)) throw e;
  }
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
  if (want && !HEX_40.test(want)) {
    return { ok: false, sha: null, problems: [`invalid expected commit SHA: ${expectedSha}`] };
  }
  const seen = new Map();
  for (const entry of refs) {
    const path = entry?.path ?? "(unknown workflow)";
    const sha = (entry?.sha ?? "").trim().toLowerCase();
    if (!HEX_40.test(sha)) {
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
