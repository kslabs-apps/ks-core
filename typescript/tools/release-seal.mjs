#!/usr/bin/env node
// Seals the production-signed files of a production rehearsal while they pass between jobs, so no
// artifact holds one in the clear (specs/release-workflow.md, "Production rehearsal"). Node's
// standard library only.
//
//   KS_SEAL=<secret> node release-seal.mjs seal|open <folder>
//
// `seal` replaces every .apk and .aab with <name>.sealed (AES-256-GCM, the key made from KS_SEAL
// and the run's id); `open` puts them back. Without KS_SEAL it fails and changes nothing.

import { createCipheriv, createDecipheriv, createHmac, randomBytes } from "node:crypto";
import { readdirSync, readFileSync, realpathSync, rmSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { fileURLToPath } from "node:url";

const SIGNED = /\.(apk|aab)$/i;
const SEALED = ".sealed";

function key(env) {
  if (!env.KS_SEAL || !env.GITHUB_RUN_ID) throw new Error("KS_SEAL (and GITHUB_RUN_ID) must be set");
  return createHmac("sha256", env.KS_SEAL).update(`ks-rehearsal:${env.GITHUB_RUN_ID}`).digest();
}

/** Seals the signed files of `dir`; their names. */
export function seal(dir, env = process.env) {
  const k = key(env);
  const files = readdirSync(dir).filter((f) => SIGNED.test(f));
  for (const f of files) {
    const iv = randomBytes(12);
    const cipher = createCipheriv("aes-256-gcm", k, iv);
    cipher.setAAD(Buffer.from(f));
    const body = Buffer.concat([cipher.update(readFileSync(join(dir, f))), cipher.final()]);
    writeFileSync(join(dir, f + SEALED), Buffer.concat([iv, cipher.getAuthTag(), body]));
    rmSync(join(dir, f));
  }
  return files;
}

/** Opens the sealed files of `dir`; their names. Fails on a wrong key or a changed file. */
export function open(dir, env = process.env) {
  const k = key(env);
  return readdirSync(dir).filter((f) => f.endsWith(SEALED)).map((f) => {
    const name = f.slice(0, -SEALED.length);
    const data = readFileSync(join(dir, f));
    const decipher = createDecipheriv("aes-256-gcm", k, data.subarray(0, 12), { authTagLength: 16 });
    decipher.setAAD(Buffer.from(name));
    decipher.setAuthTag(data.subarray(12, 28));
    writeFileSync(join(dir, name), Buffer.concat([decipher.update(data.subarray(28)), decipher.final()]));
    rmSync(join(dir, f));
    return name;
  });
}

function main([command, dir]) {
  if (!["seal", "open"].includes(command) || !dir) { console.error("usage: release-seal.mjs seal|open <folder>"); return 2; }
  try {
    const files = (command === "seal" ? seal : open)(dir);
    console.log(`release-seal ${command}: ${files.join(", ") || "no file"}`);
    return 0;
  } catch (e) {
    console.log(`::error::release-seal ${command}: ${e.message}`);
    return 1;
  }
}

if (process.argv[1] && realpathSync(fileURLToPath(import.meta.url)) === realpathSync(process.argv[1])) process.exit(main(process.argv.slice(2)));
