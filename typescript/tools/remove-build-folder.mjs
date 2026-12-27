// Removes one build folder on the Windows PC (specs/own-build.md). release-build.mjs sends this file
// through SSH to the PC's node, so it also works when the build never got as far as unpacking the
// tools; it therefore imports only Node's standard library. A junction in the folder leads into the
// kept third-party code, so every link is taken away first, itself and never what is behind it.

import { lstatSync, readdirSync, rmSync, unlinkSync } from "node:fs";
import { dirname, join } from "node:path";

/** Strict allowlist of the folders on the Windows PC that a build may remove again. */
export function isSafeRemoteBuildDir(path) {
  return /^C:\/ks-release-build\/[a-z][a-z0-9-]*-(?:prod|dev)-\d+\.\d+\.\d+-[0-9a-f]{12}-\d+$/.test(String(path || ""));
}

/** Also true for a link that leads nowhere, and for a junction. False when there is nothing. */
export const isLink = (path) => lstatSync(path, { throwIfNoEntry: false })?.isSymbolicLink() === true;

/** Takes a link away, whether it leads anywhere or not. What is no link stays. */
export function unlinkLink(path) {
  if (isLink(path)) unlinkSync(path);
}

/** Removes `dir` and all in it, but nothing behind a link in it. A link that cannot be taken away stops it. */
export function removeWithoutFollowing(dir) {
  // Behind a link the names below would mean another folder.
  for (const path of [dirname(dir), dir]) if (isLink(path)) throw new Error(`${path} is a link; nothing was removed`);
  if (!lstatSync(dir, { throwIfNoEntry: false })) return;
  const unlinkAll = (folder) => {
    for (const entry of readdirSync(folder, { withFileTypes: true })) {
      const path = join(folder, entry.name);
      if (entry.isSymbolicLink()) unlinkSync(path);
      else if (entry.isDirectory()) unlinkAll(path);
    }
  };
  unlinkAll(dir);
  rmSync(dir, { recursive: true, force: true, maxRetries: 5, retryDelay: 250 });
}

/** The same, for a build folder of ours only: checked again on the computer that removes it. */
export function removeBuildFolder(dir) {
  if (!isSafeRemoteBuildDir(dir)) throw new Error(`not a build folder: ${dir}`);
  removeWithoutFollowing(dir);
}
