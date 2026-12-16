//! Our own signature of a release (specs/app-update.md, "Signed updates"), the counterpart of
//! `UpdateSignature.kt`: the release workflow signs the release's `SHA256SUMS` with the suite's
//! update key (Ed25519) and attaches `SHA256SUMS.sig`, so an app can tell a release the workflow
//! made from files someone else put there.
//!
//! Only with the feature `signed-update`. The one third-party crate in this repository,
//! `ed25519-dalek` (verification only), is used here and in nowhere else but the Mac install
//! (specs/dependencies.md). Keys, headers and base64 are read by our own code below.

use ed25519_dalek::{Signature, VerifyingKey};

/// The release's list of checksums.
pub const SUMS_NAME: &str = "SHA256SUMS";
/// Its signature: 64 bytes in base64, one line.
pub const SIGNATURE_NAME: &str = "SHA256SUMS.sig";

/// The public keys of the KS-Suite update key, the one in use and the spare (made 2026-12-01); a
/// release signed by either is accepted. The same two as `DesktopInstaller.SUITE_PUBLIC_KEYS`
/// (a test keeps them equal). Public: the private keys are the owner's.
pub const SUITE_PUBLIC_KEYS: [&str; 2] = [
    "MCowBQYDK2VwAyEA6mIx9vHeHPRrm15yIMKhVJW+t8bbUAa0FVx5/gkKxRQ=",
    "MCowBQYDK2VwAyEAtrGyXoLmofDh0lzNt4J4FGHUqG8mdovcIqk6W1UnWwA=",
];

/// The answer of [`check`]. (Unlike Kotlin there is no "unavailable": the crate is compiled in.)
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Check {
    Valid,
    /// Not a signature of these bytes by any of the keys.
    Invalid,
}

/// The fixed start of an Ed25519 X.509 `SubjectPublicKeyInfo`: SEQUENCE(42), SEQUENCE(5), OID
/// 1.3.101.112, BIT STRING(33) with no unused bits. The 32 key bytes follow.
const SPKI_HEADER: [u8; 12] = [0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00];

/// Standard padded base64 (RFC 4648 section 4), surrounding whitespace trimmed; `None` for
/// anything else (other alphabets, inner whitespace, missing or misplaced padding).
pub(crate) fn base64_decode(text: &str) -> Option<Vec<u8>> {
    let bytes = text.trim().as_bytes();
    if !bytes.len().is_multiple_of(4) {
        return None;
    }
    let value = |c: u8| match c {
        b'A'..=b'Z' => Some(c - b'A'),
        b'a'..=b'z' => Some(c - b'a' + 26),
        b'0'..=b'9' => Some(c - b'0' + 52),
        b'+' => Some(62),
        b'/' => Some(63),
        _ => None,
    };
    let mut out = Vec::with_capacity(bytes.len() / 4 * 3);
    let groups = bytes.len() / 4;
    for (i, g) in bytes.chunks(4).enumerate() {
        let last = i + 1 == groups;
        let pad = if last { g.iter().rev().take_while(|c| **c == b'=').count() } else { 0 };
        if pad > 2 {
            return None;
        }
        let mut n = 0u32;
        for (j, c) in g.iter().enumerate() {
            let v = if j >= 4 - pad { 0 } else { u32::from(value(*c)?) };
            n = n << 6 | v;
        }
        out.extend_from_slice(&n.to_be_bytes()[1..4 - pad]);
    }
    Some(out)
}

/// The key in a public key's text (base64 of its 44-byte SPKI); `None` unless it is one.
fn public_key(text: &str) -> Option<VerifyingKey> {
    let der = base64_decode(text)?;
    if der.len() != 44 || der[..12] != SPKI_HEADER {
        return None;
    }
    let raw: [u8; 32] = der[12..].try_into().ok()?;
    VerifyingKey::from_bytes(&raw).ok()
}

/// Whether `signature` (the text of [`SIGNATURE_NAME`]) signs `sums` with one of `public_keys`:
/// each an Ed25519 public key in base64 (X.509 `SubjectPublicKeyInfo`, as ks-utility's
/// `update-sign.mjs keygen` prints it). A key that cannot be read does not stop the others.
pub fn check(sums: &[u8], signature: &str, public_keys: &[&str]) -> Check {
    let Some(raw) = base64_decode(signature) else { return Check::Invalid };
    let Ok(raw) = <[u8; 64]>::try_from(raw) else { return Check::Invalid };
    let signature = Signature::from_bytes(&raw);
    let valid = public_keys.iter().filter_map(|t| public_key(t)).any(|k| k.verify_strict(sums, &signature).is_ok());
    if valid { Check::Valid } else { Check::Invalid }
}

/// The SHA-256 (lower case) that `sums` lists for the file `name`; `None` when it lists none, or
/// two that differ. Lines are `sha256sum`'s: the digest, two spaces (or a space and `*`), the name.
pub fn checksum(sums: &[u8], name: &str) -> Option<String> {
    let text = String::from_utf8_lossy(sums);
    let mut found: Option<String> = None;
    for line in text.split('\n') {
        let line = line.strip_suffix('\r').unwrap_or(line);
        let Some((digest, rest)) = line.split_at_checked(64) else { continue };
        if !digest.bytes().all(|b| b.is_ascii_hexdigit()) {
            continue;
        }
        let Some(file) = rest.strip_prefix("  ").or_else(|| rest.strip_prefix(" *")).or_else(|| rest.strip_prefix(' ')) else { continue };
        if file != name || file.is_empty() {
            continue;
        }
        let digest = digest.to_ascii_lowercase();
        match &found {
            Some(d) if *d != digest => return None,
            _ => found = Some(digest),
        }
    }
    found
}

#[cfg(test)]
mod tests {
    use super::*;

    // Throwaway keys made by `typescript/tools/update-sign.mjs keygen`; the signatures are Node's
    // (Ed25519 over IMAGE_SUMS), so Node's signing and this check agree.
    const KEY_A: &str = "MCowBQYDK2VwAyEALD0hsMrYsmZD8d0wpiFzNCFuv8BlVozr3RPnNQP7QC4=";
    const KEY_B: &str = "MCowBQYDK2VwAyEAIImUe/67vnZJwuraGA2zPabtTHmZ08amdQk7Y4tW3eI=";
    const KEY_C: &str = "MCowBQYDK2VwAyEA/3Fd0rAKFX+S2+a8k1B0615m/faQ6Uoelj2spgDGnh0=";
    const SIG_A: &str = "/xe+LaYPr6pkZekh/Rsfs4M/84pNlAFguwHCigM7befRl4Lyh6iNLNbrEwS18eTbJjDgjRsZN4AYnsxcNa1fCw==";
    const SIG_B: &str = "QHlO8TH8849PyrJHAjBlXS+Jv1pKjt23UR+ZAR73+N0/QjqAyTe0mSsRnhfAzYjbO7EM2LwJ3VEvmm86HVEqDw==";
    const SIG_C: &str = "Ba9TPu4Z3jQ3Fn/UmDEqhJ+GrGQQB4nIT6Tcap614YcoIViW8XsZ0zT3hQD9LvIqvBjNFINKUTHB+uTtqZv6DA==";
    const IMAGE_SUMS: &[u8] = b"6105d6cc76af400325e94d588ce511be5bfdbb73b437dc51eca43917d7a43e3d  player-v1.1.0-macos-arm64.dmg\n";
    /// The same vector as `typescript/test/updateSign.test.ts` and the Kotlin test.
    const NODE_PUBLIC_KEY: &str = "MCowBQYDK2VwAyEAlFYTQacfaDH6y9oMzAmjE0HVBSCJtveKCUlU4FZmz6A=";
    const NODE_SIGNATURE: &str = "S6o+U7nXGylc93/t0kcNjWQ1c3hqsHATBnor6ZPN+5IL1SJP7NduI7ADDJ4mewxj/ckrncxIC/m1SRTGQ8hnBQ==";

    fn check(sums: &[u8], sig: &str, keys: &[&str]) -> Check {
        super::check(sums, sig, keys)
    }

    #[test]
    fn the_signature_of_either_key_is_accepted_and_no_other_is() {
        assert_eq!(check(IMAGE_SUMS, SIG_A, &[KEY_A, KEY_B]), Check::Valid);
        assert_eq!(check(IMAGE_SUMS, SIG_B, &[KEY_A, KEY_B]), Check::Valid);
        assert_eq!(check(IMAGE_SUMS, &format!("  {SIG_A}\n"), &[KEY_A]), Check::Valid);
        assert_eq!(check(IMAGE_SUMS, SIG_C, &[KEY_A, KEY_B]), Check::Invalid);
        assert_eq!(check(IMAGE_SUMS, SIG_C, &[KEY_C]), Check::Valid);
        assert_eq!(check(IMAGE_SUMS, SIG_A, &[KEY_B]), Check::Invalid);
        assert_eq!(check(IMAGE_SUMS, SIG_A, &[]), Check::Invalid);
    }

    #[test]
    fn one_changed_byte_in_the_sums_or_the_signature_is_invalid() {
        let mut sums = IMAGE_SUMS.to_vec();
        sums[3] ^= 1;
        assert_eq!(check(&sums, SIG_A, &[KEY_A]), Check::Invalid);
        let mut raw = base64_decode(SIG_A).unwrap();
        raw[10] ^= 1;
        let changed: String = encode(&raw);
        assert_eq!(check(IMAGE_SUMS, &changed, &[KEY_A]), Check::Invalid);
        // Not the signed bytes at all.
        assert_eq!(check(b"", SIG_A, &[KEY_A]), Check::Invalid);
    }

    #[test]
    fn a_key_that_cannot_be_read_is_not_a_key_and_does_not_stop_the_others() {
        let der = base64_decode(KEY_A).unwrap();
        let mut bad_header = der.clone();
        bad_header[3] ^= 1;
        let short = &der[..43];
        let mut long = der.clone();
        long.push(0);
        for bad in [encode(&bad_header), encode(short), encode(&long), "rubbish".to_owned(), String::new(), KEY_A.replace('=', "")] {
            assert_eq!(check(IMAGE_SUMS, SIG_A, &[&bad]), Check::Invalid, "{bad}");
            assert_eq!(check(IMAGE_SUMS, SIG_A, &[&bad, KEY_A]), Check::Valid, "{bad}");
        }
    }

    #[test]
    fn bad_base64_and_an_empty_signature_are_invalid() {
        for sig in ["", "   ", "not base64 !", &SIG_A[..SIG_A.len() - 4], &SIG_A.replace("==", ""), &SIG_A.replace('/', "_"), "AAAA"] {
            assert_eq!(check(IMAGE_SUMS, sig, &[KEY_A]), Check::Invalid, "{sig}");
        }
        // A signature of 63 or 65 bytes is no signature.
        assert_eq!(check(IMAGE_SUMS, &encode(&[7; 63]), &[KEY_A]), Check::Invalid);
        assert_eq!(check(IMAGE_SUMS, &encode(&[7; 65]), &[KEY_A]), Check::Invalid);
    }

    #[test]
    fn a_signature_made_by_the_release_tool_is_accepted() {
        let sums = b"0000000000000000000000000000000000000000000000000000000000000000  app-v1.1.0-macos-arm64.dmg\n";
        assert_eq!(check(sums, NODE_SIGNATURE, &[NODE_PUBLIC_KEY]), Check::Valid);
    }

    #[test]
    fn base64_is_standard_padded_base64_only() {
        assert_eq!(base64_decode("").unwrap(), b"");
        assert_eq!(base64_decode("Zg==").unwrap(), b"f");
        assert_eq!(base64_decode("Zm8=").unwrap(), b"fo");
        assert_eq!(base64_decode(" Zm9v\n").unwrap(), b"foo");
        assert_eq!(base64_decode("+/+/").unwrap(), [0xfb, 0xff, 0xbf]);
        for bad in ["Z", "Zg=", "Zg", "Z===", "====", "Zg==Zg==", "Zm9v=", "Zm 9v", "Zm9v!", "-_-_", "Zg=a"] {
            assert_eq!(base64_decode(bad), None, "{bad}");
        }
    }

    fn encode(bytes: &[u8]) -> String {
        const A: &[u8] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
        let mut out = String::new();
        for c in bytes.chunks(3) {
            let n = c.iter().enumerate().fold(0u32, |n, (i, b)| n | u32::from(*b) << (16 - 8 * i));
            for i in 0..4 {
                if i <= c.len() { out.push(A[(n >> (18 - 6 * i) & 63) as usize] as char) } else { out.push('=') }
            }
        }
        out
    }

    #[test]
    fn the_checksum_is_the_one_listed_for_the_name() {
        let a = "a".repeat(64);
        let b = "B".repeat(64);
        let list = format!("{a}  one.dmg\r\n{b} *two.dmg\n{a}  twice.dmg\n{b}  twice.dmg\n{a}  same.dmg\n{a}  same.dmg\n").into_bytes();
        assert_eq!(checksum(&list, "one.dmg"), Some(a.clone()));
        assert_eq!(checksum(&list, "two.dmg"), Some(b.to_lowercase()));
        assert_eq!(checksum(&list, "twice.dmg"), None);
        assert_eq!(checksum(&list, "same.dmg"), Some(a));
        assert_eq!(checksum(&list, "three.dmg"), None);
        assert_eq!(checksum(&list, ""), None);
        assert_eq!(checksum(&list, ".dmg"), None);
        assert_eq!(checksum(b"short  x.dmg\n", "x.dmg"), None);
    }

    /// The Kotlin and Rust lists, and Node's, are one list; both keys are keys this code reads.
    #[test]
    fn the_suites_keys_are_the_same_in_kotlin_and_in_rust_and_both_are_readable() {
        let kotlin = std::fs::read_to_string(concat!(env!("CARGO_MANIFEST_DIR"), "/../kotlin/utility-app-update/src/main/kotlin/com/ks/utility/appupdate/DesktopInstaller.kt")).unwrap();
        let listed: Vec<&str> = kotlin.lines().filter_map(|l| l.trim().strip_prefix("\"MCow")).filter_map(|l| l.strip_suffix("\",")).collect();
        let listed: Vec<String> = listed.iter().map(|k| format!("MCow{k}")).collect();
        assert_eq!(listed, SUITE_PUBLIC_KEYS);
        for key in SUITE_PUBLIC_KEYS {
            assert!(public_key(key).is_some(), "{key}");
        }
    }
}
