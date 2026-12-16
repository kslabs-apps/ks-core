#!/usr/bin/env node
// The suite's update signature (specs/app-update.md, "Signed updates"): Ed25519 over a release's
// SHA256SUMS. Node's own crypto, no dependency.
//
//   update-sign.mjs keygen <private-key.pem>
//       Makes a key pair: the private key goes into the new file (never printed), the public key
//       is printed. Run twice for the key in use and the spare.
//   update-sign.mjs sign <SHA256SUMS> <SHA256SUMS.sig> [--public-keys "<key> <key>"]
//       Signs with the private key in the environment variable KS_UPDATE_KEY (the PEM file's
//       text), and writes the signature only when one of the public keys, those the apps carry,
//       accepts it. Without --public-keys they are the suite's.
//   update-sign.mjs verify <SHA256SUMS> <SHA256SUMS.sig> [--public-keys "<key> <key>"]
import { createPrivateKey, createPublicKey, generateKeyPairSync, sign, verify } from "node:crypto";
import { readFileSync, realpathSync, writeFileSync } from "node:fs";
import { pathToFileURL } from "node:url";

/**
 * The KS-Suite apps' keys, the one in use and the spare, as DesktopInstaller.SUITE_PUBLIC_KEYS
 * holds them (a test keeps the two equal).
 */
export const SUITE_PUBLIC_KEYS =
  "MCowBQYDK2VwAyEA6mIx9vHeHPRrm15yIMKhVJW+t8bbUAa0FVx5/gkKxRQ= " +
  "MCowBQYDK2VwAyEAtrGyXoLmofDh0lzNt4J4FGHUqG8mdovcIqk6W1UnWwA=";

/** A public key as the apps list it: base64 of its SubjectPublicKeyInfo. */
export const publicKeyText = (key) => createPublicKey(key).export({ type: "spki", format: "der" }).toString("base64");

function publicKeys(list) {
  const texts = (list ?? "").split(/\s+/).filter(Boolean);
  if (texts.length === 0) throw new Error("no public key was given (--public-keys)");
  return texts.map((text) => {
    const key = createPublicKey({ key: Buffer.from(text, "base64"), format: "der", type: "spki" });
    if (key.asymmetricKeyType !== "ed25519") throw new Error("a public key is not an Ed25519 key");
    return key;
  });
}

/** Whether `signature` (base64) signs `data` with one of the public keys in `list`. */
export function accepted(data, signature, list) {
  const bytes = Buffer.from(signature.trim(), "base64");
  return publicKeys(list).some((key) => verify(null, data, key, bytes));
}

/** The signature of `data`, as the text of SHA256SUMS.sig; throws unless a key in `list` accepts it. */
export function signed(data, privatePem, list) {
  let key;
  try {
    key = createPrivateKey(privatePem);
  } catch {
    // Node's message could quote the key.
    throw new Error("KS_UPDATE_KEY is not a private key in PEM form");
  }
  if (key.asymmetricKeyType !== "ed25519") throw new Error("KS_UPDATE_KEY is not an Ed25519 key");
  const signature = sign(null, data, key).toString("base64") + "\n";
  if (!accepted(data, signature, list)) {
    throw new Error("KS_UPDATE_KEY does not belong to any of the public keys the apps carry; they would refuse this release");
  }
  return signature;
}

function main(args, env) {
  const [command, ...rest] = args;
  const at = rest.indexOf("--public-keys");
  const list = at >= 0 ? rest[at + 1] : SUITE_PUBLIC_KEYS;
  const files = at >= 0 ? [...rest.slice(0, at), ...rest.slice(at + 2)] : rest;
  if (command === "keygen" && files.length === 1) {
    const { privateKey } = generateKeyPairSync("ed25519");
    // Never over an existing file, and readable by its owner only.
    writeFileSync(files[0], privateKey.export({ type: "pkcs8", format: "pem" }), { flag: "wx", mode: 0o600 });
    console.log(publicKeyText(privateKey));
  } else if (command === "sign" && files.length === 2) {
    if (!env.KS_UPDATE_KEY) throw new Error("KS_UPDATE_KEY is not set");
    writeFileSync(files[1], signed(readFileSync(files[0]), env.KS_UPDATE_KEY, list));
    console.log(`signed ${files[0]}`);
  } else if (command === "verify" && files.length === 2) {
    if (!accepted(readFileSync(files[0]), readFileSync(files[1], "utf8"), list)) throw new Error("the signature is not accepted");
    console.log("the signature is accepted");
  } else {
    throw new Error("usage: update-sign.mjs keygen <file> | sign|verify <SHA256SUMS> <SHA256SUMS.sig> [--public-keys \"<key> …\"]");
  }
}

// Run as a command, also through a link: a check that missed it would sign nothing and succeed.
if (process.argv[1] && import.meta.url === pathToFileURL(realpathSync(process.argv[1])).href) {
  try {
    main(process.argv.slice(2), process.env);
  } catch (e) {
    console.error(`update-sign: ${e.message}`);
    process.exit(1);
  }
}
