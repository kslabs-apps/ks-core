//! The dependency guard (specs/dependencies.md, "Ed25519 verification for signed updates"): the
//! default build has no dependency at all, and the `signed-update` build has exactly the crates
//! recorded below, so a version bump that pulls in something new stops CI.
//! The list is the one in specs/log.md (2026-12-04), from
//! `cargo tree -e normal --features signed-update --target all --prefix none --locked`.

use std::collections::BTreeSet;
use std::process::Command;

/// What the `signed-update` build brings (all targets, so a Windows or Linux build is covered
/// too); the first line is this crate.
const SIGNED_UPDATE_TREE: &[&str] = &[
    "block-buffer v0.10.4",
    "cfg-if v1.0.5",
    "cpufeatures v0.2.17",
    "crypto-common v0.1.7",
    "curve25519-dalek v4.1.3",
    "curve25519-dalek-derive v0.1.1",
    "digest v0.10.7",
    "ed25519 v2.2.3",
    "ed25519-dalek v2.2.0",
    "fiat-crypto v0.2.9",
    "generic-array v0.14.7",
    "libc v0.2.191",
    "proc-macro2 v1.0.107",
    "quote v1.0.47",
    "sha2 v0.10.9",
    "signature v2.2.0",
    "subtle v2.6.1",
    "syn v2.0.119",
    "typenum v1.20.1",
    "unicode-ident v1.0.27",
];

/// The crates (name and version) in the tree, without this crate.
fn tree(features: &[&str]) -> BTreeSet<String> {
    let mut cmd = Command::new(env!("CARGO"));
    cmd.args(["tree", "-e", "normal", "--target", "all", "--prefix", "none", "--locked", "--manifest-path", concat!(env!("CARGO_MANIFEST_DIR"), "/Cargo.toml")]);
    cmd.args(features);
    let out = cmd.output().expect("cargo tree runs");
    assert!(out.status.success(), "cargo tree failed: {}", String::from_utf8_lossy(&out.stderr));
    String::from_utf8(out.stdout)
        .unwrap()
        .lines()
        .map(|l| l.trim_end_matches(" (*)").trim_end_matches(" (proc-macro)").to_owned())
        .filter(|l| !l.starts_with("ks-utility "))
        .collect()
}

#[test]
fn the_default_build_has_no_dependency() {
    assert_eq!(tree(&[]), BTreeSet::new());
}

#[test]
fn the_signed_update_build_has_only_the_recorded_crates() {
    let expected: BTreeSet<String> = SIGNED_UPDATE_TREE.iter().map(|s| (*s).to_owned()).collect();
    assert_eq!(tree(&["--features", "signed-update"]), expected);
}

#[test]
fn the_dependency_is_exact_has_no_features_and_is_optional() {
    let manifest = std::fs::read_to_string(concat!(env!("CARGO_MANIFEST_DIR"), "/Cargo.toml")).unwrap();
    assert!(manifest.contains(r#"ed25519-dalek = { version = "=2.2.0", default-features = false, optional = true }"#));
    assert!(manifest.contains(r#"signed-update = ["app-update", "dep:ed25519-dalek"]"#));
    assert!(manifest.contains(r#"default = ["app-update", "http"]"#));
    // Known RustSec advisories: ed25519-dalek 2.0 or later, curve25519-dalek 4.1.3 or later.
    assert!(SIGNED_UPDATE_TREE.contains(&"curve25519-dalek v4.1.3"));
}

#[test]
fn no_module_but_the_update_signature_and_install_uses_the_crate() {
    let src = std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("src");
    fn walk(dir: &std::path::Path, found: &mut Vec<String>) {
        for e in std::fs::read_dir(dir).unwrap() {
            let p = e.unwrap().path();
            if p.is_dir() {
                walk(&p, found);
            } else if p.extension().is_some_and(|e| e == "rs") && std::fs::read_to_string(&p).unwrap().contains("ed25519_dalek") {
                found.push(p.to_string_lossy().into_owned());
            }
        }
    }
    let mut found = Vec::new();
    walk(&src, &mut found);
    assert!(found.iter().all(|p| p.replace('\\', "/").ends_with("app_update/signature.rs")), "{found:?}");
}

/// The features cargo turns on for this crate, from the first line of `cargo tree -f "{p} [{f}]"`.
fn enabled_features(extra: &[&str]) -> Vec<String> {
    let mut cmd = Command::new(env!("CARGO"));
    cmd.args(["tree", "-f", "{p} [{f}]", "--prefix", "none", "--locked", "--manifest-path", concat!(env!("CARGO_MANIFEST_DIR"), "/Cargo.toml")]);
    cmd.args(extra);
    let out = cmd.output().expect("cargo tree runs");
    assert!(out.status.success(), "cargo tree failed: {}", String::from_utf8_lossy(&out.stderr));
    let text = String::from_utf8(out.stdout).unwrap();
    let list = text.lines().next().unwrap().rsplit_once('[').unwrap().1.trim_end_matches(']');
    list.split(',').filter(|f| !f.is_empty()).map(str::to_owned).collect()
}

// The self-test helpers (specs/self-test.md, D61) are DEV only: off by default, so a production build,
// which names no feature, has none of their code, and on they add no crate.
#[test]
fn the_self_test_feature_is_off_by_default_and_adds_no_crate() {
    assert!(!enabled_features(&[]).iter().any(|f| f == "ks-selftest"));
    assert!(enabled_features(&["--features", "ks-selftest"]).iter().any(|f| f == "ks-selftest"), "the check can see the feature when it is on");
    assert_eq!(tree(&["--features", "ks-selftest"]), BTreeSet::new());
    let manifest = std::fs::read_to_string(concat!(env!("CARGO_MANIFEST_DIR"), "/Cargo.toml")).unwrap();
    assert!(manifest.contains("ks-selftest = []"));
    assert!(manifest.contains(r#"default = ["app-update", "http"]"#));
}

// The curl-based update transport uses the system curl binary: off by default, and adds no crate.
#[test]
fn the_curl_transport_feature_is_off_by_default_and_adds_no_crate() {
    assert!(!enabled_features(&[]).iter().any(|f| f == "curl-transport"));
    assert!(enabled_features(&["--features", "curl-transport"]).iter().any(|f| f == "curl-transport"), "the check can see the feature when it is on");
    assert_eq!(tree(&["--features", "curl-transport"]), BTreeSet::new());
    let manifest = std::fs::read_to_string(concat!(env!("CARGO_MANIFEST_DIR"), "/Cargo.toml")).unwrap();
    assert!(manifest.contains(r#"curl-transport = ["app-update", "http"]"#));
    assert!(manifest.contains(r#"default = ["app-update", "http"]"#));
}
