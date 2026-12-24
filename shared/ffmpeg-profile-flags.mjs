#!/usr/bin/env node
// Single-source FFmpeg profile manifest loader, validator, and CLI helper.
// Standard library only (zero npm dependencies).

import { readFileSync } from "node:fs";
import { resolve } from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";

export const REQUIRED_PROFILES = Object.freeze([
  "griha-macos-arm64",
  "griha-windows-x64",
  "garuda-macos-arm64",
  "garuda-windows-x64",
]);

export const DEFAULT_MANIFEST_PATH = fileURLToPath(
  new URL("./ffmpeg-profiles.json", import.meta.url),
);

const SHA256_RE = /^[0-9a-f]{64}$/;
const DISALLOWED_FLAG_RE = /^--enable-(?:gpl|nonfree|version3)(?:=|$)/i;
const NEWLINE_RE = /[\r\n]/;

function assertSourceEntry(name, entry) {
  if (!entry || typeof entry !== "object" || Array.isArray(entry)) {
    throw new Error(`manifest.${name} must be an object`);
  }
  if (typeof entry.version !== "string" || entry.version.length === 0 || NEWLINE_RE.test(entry.version)) {
    throw new Error(`manifest.${name}.version must be a non-empty single-line string`);
  }
  if (typeof entry.url !== "string" || NEWLINE_RE.test(entry.url)) {
    throw new Error(`manifest.${name}.url must be a single-line HTTPS URL`);
  }
  let parsed;
  try {
    parsed = new URL(entry.url);
  } catch {
    throw new Error(`manifest.${name}.url is not a valid URL: ${entry.url}`);
  }
  if (parsed.protocol !== "https:") {
    throw new Error(`manifest.${name}.url must use https:// (got ${parsed.protocol})`);
  }
  if (typeof entry.sha256 !== "string" || !SHA256_RE.test(entry.sha256)) {
    throw new Error(`manifest.${name}.sha256 must be a lowercase 64-character hex SHA-256 string`);
  }
}

export function validateManifest(manifest) {
  if (!manifest || typeof manifest !== "object" || Array.isArray(manifest)) {
    throw new Error("manifest must be a JSON object");
  }
  assertSourceEntry("ffmpeg", manifest.ffmpeg);
  assertSourceEntry("zlib", manifest.zlib);

  if (!manifest.profiles || typeof manifest.profiles !== "object" || Array.isArray(manifest.profiles)) {
    throw new Error("manifest.profiles must be an object");
  }
  for (const profileName of REQUIRED_PROFILES) {
    if (!Object.prototype.hasOwnProperty.call(manifest.profiles, profileName)) {
      throw new Error(`manifest.profiles is missing required profile: ${profileName}`);
    }
  }
  for (const [profileName, profile] of Object.entries(manifest.profiles)) {
    if (!profile || typeof profile !== "object" || Array.isArray(profile)) {
      throw new Error(`manifest.profiles.${profileName} must be an object`);
    }
    if (!Array.isArray(profile.flags) || profile.flags.length === 0) {
      throw new Error(`manifest.profiles.${profileName}.flags must be a non-empty array`);
    }
    for (const flag of profile.flags) {
      if (typeof flag !== "string" || flag.length === 0 || NEWLINE_RE.test(flag)) {
        throw new Error(`manifest.profiles.${profileName}.flags contains an invalid entry`);
      }
      if (DISALLOWED_FLAG_RE.test(flag.trim())) {
        throw new Error(
          `manifest.profiles.${profileName} contains disallowed LGPL-violating flag: ${flag}`,
        );
      }
    }
  }
  return manifest;
}

export function loadManifest(manifestPath = DEFAULT_MANIFEST_PATH) {
  const raw = readFileSync(manifestPath, "utf8");
  const parsed = JSON.parse(raw);
  return validateManifest(parsed);
}

export function getProfileFlags(manifest, profileName) {
  validateManifest(manifest);
  if (!Object.prototype.hasOwnProperty.call(manifest.profiles, profileName)) {
    throw new Error(`Unknown FFmpeg profile: ${profileName}`);
  }
  return [...manifest.profiles[profileName].flags];
}

export function getSourceEnv(manifest) {
  validateManifest(manifest);
  return {
    FFMPEG_VERSION: manifest.ffmpeg.version,
    FFMPEG_URL: manifest.ffmpeg.url,
    FFMPEG_SHA256: manifest.ffmpeg.sha256,
    ZLIB_VERSION: manifest.zlib.version,
    ZLIB_URL: manifest.zlib.url,
    ZLIB_SHA256: manifest.zlib.sha256,
  };
}

function usage() {
  process.stderr.write(
    [
      "Usage:",
      "  node shared/ffmpeg-profile-flags.mjs check [manifestPath]",
      "  node shared/ffmpeg-profile-flags.mjs env [manifestPath]",
      "  node shared/ffmpeg-profile-flags.mjs flags <profile> [manifestPath]",
      "",
    ].join("\n"),
  );
  process.exit(1);
}

function main(argv) {
  const [command, arg1, arg2] = argv;
  if (!command) usage();

  if (command === "check") {
    const manifestPath = arg1 ? resolve(arg1) : DEFAULT_MANIFEST_PATH;
    const manifest = loadManifest(manifestPath);
    const count = Object.keys(manifest.profiles).length;
    process.stdout.write(`OK: ${count} FFmpeg profiles validated (FFmpeg ${manifest.ffmpeg.version}, zlib ${manifest.zlib.version})\n`);
    return;
  }

  if (command === "env") {
    const manifestPath = arg1 ? resolve(arg1) : DEFAULT_MANIFEST_PATH;
    const env = getSourceEnv(loadManifest(manifestPath));
    for (const [key, value] of Object.entries(env)) {
      process.stdout.write(`${key}=${value}\n`);
    }
    return;
  }

  if (command === "flags") {
    if (!arg1) usage();
    const manifestPath = arg2 ? resolve(arg2) : DEFAULT_MANIFEST_PATH;
    const flags = getProfileFlags(loadManifest(manifestPath), arg1);
    for (const flag of flags) {
      process.stdout.write(`${flag}\n`);
    }
    return;
  }

  usage();
}

const isEntrypoint =
  process.argv[1] && import.meta.url === pathToFileURL(resolve(process.argv[1])).href;
if (isEntrypoint) {
  try {
    main(process.argv.slice(2));
  } catch (err) {
    process.stderr.write(`${err instanceof Error ? err.message : String(err)}\n`);
    process.exit(1);
  }
}
