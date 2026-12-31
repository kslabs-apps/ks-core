// Shared Git object ID regexes supporting both SHA-1 (40 hex) and Git 3.0 SHA-256 (64 hex).
// Do NOT use for X.509 certificate SHA-1 thumbprints (e.g. mac-keychain.mjs `security find-identity`).

export const GIT_OID_FULL = /^(?:[0-9a-f]{40}|[0-9a-f]{64})$/i;
export const GIT_OID_FULL_LOWER = /^(?:[0-9a-f]{40}|[0-9a-f]{64})$/;
export const GIT_OID_PREFIX = /^[0-9a-f]{7,64}$/i;
export const GIT_OID_PREFIX_LOWER = /^[0-9a-f]{7,64}$/;

/** Regex fragments (unanchored) for embedding inside larger line/URL parsers. */
export const GIT_OID_HEX_SRC = "(?:[0-9a-f]{40}|[0-9a-f]{64})";
export const GIT_OID_PREFIX_SRC = "[0-9a-f]{7,64}";

export const isFullGitOid = (value) => typeof value === "string" && GIT_OID_FULL.test(value);
export const isGitOidPrefix = (value) => typeof value === "string" && GIT_OID_PREFIX.test(value);
