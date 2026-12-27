// The Mac signing key of a release that is built on an own computer (specs/own-build.md): it lives in
// a keychain of its own that is locked and out of the search list except while signing, and it must
// be the key the installed app was signed with. Used by release-build.mjs. macOS's own tools.
// Never reads or prints a private key or a password.

import { execFileSync, spawnSync } from "node:child_process";
import { existsSync, mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { homedir, tmpdir } from "node:os";
import { join, resolve } from "node:path";
import { HEX_64, normalizeHex } from "./release-files.mjs";

export const DEFAULT_KEYCHAIN = "ks-release";
const SETUP = "run ks-core's typescript/tools/setup-release-keychain.sh first";

/**
 * Verifies the `ks-release` keychain signing certificate SHA-256 matches the
 * installed app certificate SHA-256 before signing.
 */
export function verifyMacCertMatch({ keychainCertSha256, installedAppCertSha256 }) {
  const keyHex = normalizeHex(keychainCertSha256);
  const appHex = normalizeHex(installedAppCertSha256);
  if (!HEX_64.test(keyHex)) {
    return { ok: false, problem: "keychain certificate SHA-256 is missing or invalid" };
  }
  if (!HEX_64.test(appHex)) {
    return { ok: false, problem: "installed app certificate SHA-256 is missing or invalid" };
  }
  if (keyHex !== appHex) {
    return {
      ok: false,
      problem: `Mac signing certificate SHA-256 mismatch (keychain=${keyHex}, installed=${appHex}); refusing to sign so macOS permissions are not lost`,
    };
  }
  return { ok: true, sha256: keyHex };
}

/** Reads codesign info text (stderr merged) for `appPath`. */
function readCodesignInfo(appPath, exec = execFileSync) {
  if (exec !== execFileSync) {
    return String(exec("codesign", ["-dv", "--verbose=4", appPath], { encoding: "utf8", stdio: ["ignore", "pipe", "pipe"] }) ?? "");
  }
  const r = spawnSync("codesign", ["-dv", "--verbose=4", appPath], { encoding: "utf8", stdio: ["ignore", "pipe", "pipe"] });
  return `${r.stdout ?? ""}${r.stderr ?? ""}`;
}

/**
 * Checks the keychain signing certificate against the installed app.
 * Normally requires an exact certificate SHA-256 match.
 * Allows a one-version, named `firstSigned` exception ONLY when the installed app
 * has no signing certificate (is genuinely `Signature=adhoc`), its version matches
 * `firstSigned.previousVersion`, and the release version matches `firstSigned.version`.
 */
export function verifyInstalledAppCert({ keychainCertSha256, keychainSha1 = "", refApp, version = "", firstSigned = null, exec = execFileSync }) {
  const keyHex = normalizeHex(keychainCertSha256);
  if (!HEX_64.test(keyHex)) {
    return { ok: false, problem: "keychain certificate SHA-256 is missing or invalid" };
  }
  let appSha = null;
  let readErr = null;
  try {
    appSha = readAppCertSha256(refApp, exec);
  } catch (e) {
    readErr = e;
  }
  if (appSha !== null) {
    return verifyMacCertMatch({ keychainCertSha256: keyHex, installedAppCertSha256: appSha });
  }
  if (!firstSigned) {
    return { ok: false, problem: readErr?.message || `no signing certificate found in ${refApp}` };
  }
  if (version !== firstSigned.version) {
    return {
      ok: false,
      problem: `installed app ${refApp} has no signing certificate, and firstSigned exception only allows version ${firstSigned.version} (building ${version || "unknown"})`,
    };
  }
  let info = "";
  try {
    info = readCodesignInfo(refApp, exec);
  } catch (e) {
    return { ok: false, problem: `could not inspect signature of ${refApp}: ${e.message}` };
  }
  if (!/^Signature=adhoc\b/m.test(info)) {
    return {
      ok: false,
      problem: `installed app ${refApp} is not ad hoc signed; firstSigned exception applies only to an ad hoc previous release`,
    };
  }
  let installedVersion = "";
  try {
    installedVersion = String(exec("/usr/libexec/PlistBuddy", ["-c", "Print :CFBundleShortVersionString", join(refApp, "Contents/Info.plist")], {
      encoding: "utf8",
      stdio: ["ignore", "pipe", "pipe"],
    })).trim();
  } catch (e) {
    return { ok: false, problem: `could not read version of ${refApp}: ${e.message}` };
  }
  if (installedVersion !== firstSigned.previousVersion) {
    return {
      ok: false,
      problem: `firstSigned exception only allows upgrading from ${firstSigned.previousVersion} to ${firstSigned.version}, but installed ${refApp} reports ${installedVersion || "unknown"}`,
    };
  }
  console.log(`NOTE: first-signed exception applied for ${firstSigned.previousVersion} -> ${version} (${firstSigned.reason}); installed app is ad hoc signed${keychainSha1 ? ` (keychain SHA-1=${keychainSha1})` : ""}.`);
  return { ok: true, firstSigned: true, sha256: keyHex };
}

/** Resolves a macOS keychain name (e.g. `ks-release`) or path to its absolute file path. */
export function resolveKeychainPath(keychainName) {
  if (!keychainName) throw new Error("keychain name is required");
  if (keychainName.includes("/")) return resolve(keychainName);
  if (keychainName.endsWith(".keychain-db") || keychainName.endsWith(".keychain")) {
    return join(homedir(), "Library/Keychains", keychainName);
  }
  return join(homedir(), "Library/Keychains", `${keychainName}.keychain-db`);
}

/** Parses `security list-keychains -d user` output into an array of file paths. */
export function parseKeychainList(output) {
  return String(output || "")
    .split(/\r?\n/)
    .map((line) => line.trim().replace(/^"/, "").replace(/"$/, ""))
    .filter(Boolean);
}

/**
 * Parses `security find-identity -p codesigning` lines into unique `{ sha1, name }[]`.
 * Without `-v`, `security` prints both "Matching identities" and "Valid identities only",
 * so deduplicate by `sha1` to avoid counting one trusted identity twice.
 */
export function parseCodesigningIdentities(output) {
  const found = [];
  const seen = new Set();
  for (const line of String(output || "").split(/\r?\n/)) {
    const m = /^\s*\d+\)\s+([0-9A-Fa-f]{40})\s+"([^"]+)"/.exec(line);
    if (!m) continue;
    const sha1 = m[1].toLowerCase();
    if (seen.has(sha1)) continue;
    seen.add(sha1);
    found.push({ sha1, name: m[2] });
  }
  return found;
}

/**
 * Adds `keychainName` to the front of the user keychain search list and unlocks it strictly
 * for the duration of `fn(kcPath)`, allowing up to `maxUnlockAttempts` (default 3) tries for
 * a typing mistake. Always restores the exact previous search list and locks the keychain in
 * `finally`, even when `fn` throws.
 */
export function withSigningKeychain(keychainName, fn, { exec = execFileSync, unlock = null, maxUnlockAttempts = 3 } = {}) {
  const kcPath = resolveKeychainPath(keychainName);
  if (!existsSync(kcPath)) {
    throw new Error(`release signing keychain not found: ${kcPath} (${SETUP})`);
  }
  const rawList = exec("security", ["list-keychains", "-d", "user"], {
    encoding: "utf8",
    stdio: ["ignore", "pipe", "pipe"],
  });
  const originalList = parseKeychainList(rawList);
  const withKc = [kcPath, ...originalList.filter((p) => p !== kcPath)];
  exec("security", ["list-keychains", "-d", "user", "-s", ...withKc], {
    stdio: ["ignore", "pipe", "pipe"],
  });
  try {
    let lastErr = null;
    const tries = Math.max(1, maxUnlockAttempts);
    for (let attempt = 1; attempt <= tries; attempt++) {
      try {
        if (unlock) unlock(kcPath, attempt);
        else exec("security", ["unlock-keychain", kcPath], { stdio: "inherit" });
        lastErr = null;
        break;
      } catch (e) {
        lastErr = e;
        if (attempt < tries) {
          console.error(`Keychain unlock failed (attempt ${attempt} of ${tries}); try again.`);
        }
      }
    }
    if (lastErr) throw lastErr;
    return fn(kcPath);
  } finally {
    let restoreErr = null;
    try {
      exec("security", ["list-keychains", "-d", "user", "-s", ...originalList], {
        stdio: ["ignore", "pipe", "pipe"],
      });
    } catch (e) {
      restoreErr = e;
    }
    try {
      exec("security", ["lock-keychain", kcPath], {
        stdio: ["ignore", "pipe", "pipe"],
      });
    } catch {
      // Never mask original error or search-list restore error.
    }
    if (restoreErr) throw restoreErr;
  }
}

/**
 * Reads the single code-signing identity inside `keychainPath`, verifying it is valid/trusted
 * (unless `requireTrusted === false` for throw-away self-tests), and returns `{ sha1, sha256, name }`.
 * Never reads or prints any private key.
 */
export function resolveKeychainSigningIdentity(keychainPath, { requireTrusted = true, exec = execFileSync } = {}) {
  const allOut = exec("security", ["find-identity", "-p", "codesigning", keychainPath], {
    encoding: "utf8",
    stdio: ["ignore", "pipe", "pipe"],
  });
  const allIds = parseCodesigningIdentities(allOut);
  if (allIds.length !== 1) {
    throw new Error(`expected exactly 1 code-signing identity in ${keychainPath}, found ${allIds.length}`);
  }
  const identity = allIds[0];
  if (requireTrusted) {
    const validOut = exec("security", ["find-identity", "-v", "-p", "codesigning", keychainPath], {
      encoding: "utf8",
      stdio: ["ignore", "pipe", "pipe"],
    });
    const validIds = parseCodesigningIdentities(validOut);
    if (!validIds.some((id) => id.sha1 === identity.sha1)) {
      throw new Error(`identity ${identity.sha1} ("${identity.name}") in ${keychainPath} is not trusted for code signing`);
    }
  }

  const allPems = exec("security", ["find-certificate", "-a", "-p", keychainPath], {
    encoding: "utf8",
    stdio: ["ignore", "pipe", "pipe"],
  });
  const blocks = allPems.match(/-----BEGIN CERTIFICATE-----[\s\S]*?-----END CERTIFICATE-----/g) || [];
  const tmpDir = mkdtempSync(join(tmpdir(), "ks-kc-cert-"));
  try {
    for (let i = 0; i < blocks.length; i++) {
      const certFile = join(tmpDir, `cert-${i}.pem`);
      writeFileSync(certFile, `${blocks[i]}\n`, "utf8");
      const out1 = exec("openssl", ["x509", "-in", certFile, "-noout", "-fingerprint", "-sha1"], {
        encoding: "utf8",
        stdio: ["ignore", "pipe", "pipe"],
      });
      const m1 = /SHA1 Fingerprint=([0-9A-Fa-f:]+)/i.exec(out1);
      if (!m1 || normalizeHex(m1[1]) !== identity.sha1) continue;
      const out256 = exec("openssl", ["x509", "-in", certFile, "-noout", "-fingerprint", "-sha256"], {
        encoding: "utf8",
        stdio: ["ignore", "pipe", "pipe"],
      });
      const m256 = /SHA256 Fingerprint=([0-9A-Fa-f:]+)/i.exec(out256);
      if (!m256) throw new Error(`could not read SHA-256 fingerprint for identity ${identity.sha1}`);
      return { sha1: identity.sha1, sha256: normalizeHex(m256[1]), name: identity.name };
    }
    throw new Error(`could not find certificate matching SHA-1 ${identity.sha1} in ${keychainPath}`);
  } finally {
    rmSync(tmpDir, { recursive: true, force: true });
  }
}

/**
 * Pre-compile macOS signing check: verifies without unlocking or asking for a
 * password that the release keychain exists, holds exactly one valid code-signing identity,
 * and matches the installed app's leaf SHA-256. Prints when the password will be prompted.
 */
export function preflightMacSigningCert({
  keychainName = DEFAULT_KEYCHAIN,
  refApp,
  version = "",
  firstSigned = null,
  requireTrusted = true,
  exec = execFileSync,
} = {}) {
  const kcPath = resolveKeychainPath(keychainName);
  if (!existsSync(kcPath)) {
    throw new Error(`release signing keychain not found: ${kcPath} (${SETUP})`);
  }
  if (!existsSync(refApp)) {
    throw new Error(`reference installed app not found: ${refApp}`);
  }
  const resolved = resolveKeychainSigningIdentity(kcPath, { requireTrusted: false, exec });
  const match = verifyInstalledAppCert({ keychainCertSha256: resolved.sha256, keychainSha1: resolved.sha1, refApp, version, firstSigned, exec });
  if (!match.ok) throw new Error(match.problem);

  let trusted = true;
  let trustWarning = null;
  if (requireTrusted) {
    try {
      const validOut = exec("security", ["find-identity", "-v", "-p", "codesigning", kcPath], {
        encoding: "utf8",
        stdio: ["ignore", "pipe", "pipe"],
      });
      const validIds = parseCodesigningIdentities(validOut);
      if (!validIds.some((id) => id.sha1 === resolved.sha1)) {
        trusted = false;
        trustWarning = `WARNING: could not confirm code-signing trust for ${resolved.sha1} ("${resolved.name}") while keychain "${keychainName}" is locked/outside search list; trust will be enforced as a hard stop at signing.`;
      }
    } catch (e) {
      trusted = false;
      trustWarning = `WARNING: could not query code-signing trust for ${resolved.sha1} while keychain "${keychainName}" is locked/outside search list (${e.message}); trust will be enforced as a hard stop at signing.`;
    }
    if (trustWarning) console.warn(trustWarning);
  }

  const certNote = match.firstSigned ? `first-signed exception ${firstSigned.previousVersion} -> ${version}` : `SHA-256 matches ${refApp}`;
  console.log(`Mac signing preflight OK (keychain=${keychainName}, SHA-1=${resolved.sha1}, ${certNote}).`);
  console.log(`NOTE: the password of the keychain "${keychainName}" is asked for once compiling is done.`);
  return { kcPath, ...resolved, trusted, trustWarning };
}

/**
 * Extracts the leaf certificate SHA-256 from a macOS `.app` bundle via `codesign` + `openssl`.
 * Never reads or prints any private key.
 */
export function readAppCertSha256(appPath, exec = execFileSync) {
  const tmpDir = mkdtempSync(join(tmpdir(), "ks-cert-check-"));
  try {
    const prefix = join(tmpDir, "cert");
    exec("codesign", ["-d", `--extract-certificates=${prefix}`, appPath], { stdio: ["ignore", "pipe", "pipe"] });
    const leaf = `${prefix}0`;
    if (!existsSync(leaf)) throw new Error(`no signing certificate found in ${appPath}`);
    const out = exec("openssl", ["x509", "-inform", "DER", "-in", leaf, "-noout", "-fingerprint", "-sha256"], {
      encoding: "utf8",
      stdio: ["ignore", "pipe", "pipe"],
    });
    const m = /SHA256 Fingerprint=([0-9A-Fa-f:]+)/i.exec(out);
    if (!m) throw new Error(`could not parse SHA-256 fingerprint for ${appPath}`);
    return normalizeHex(m[1]);
  } finally {
    rmSync(tmpDir, { recursive: true, force: true });
  }
}
