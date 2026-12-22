//! Verifies `rust/ks-sync` pins the exact owner-approved Option A crate versions (D73,
//! `specs/sync.md`) and forces the `serial` backend guard for RUSTSEC-2026-0620.

use std::process::Command;

#[test]
fn approved_crate_versions_and_serial_guard_are_exact() {
    let manifest =
        std::fs::read_to_string(concat!(env!("CARGO_MANIFEST_DIR"), "/Cargo.toml")).unwrap();
    for needle in [
        r#"zeroize = "1.9""#,
        r#"curve25519-dalek = { version = "=4.1.3", default-features = false, features = ["alloc", "precomputed-tables", "zeroize"] }"#,
        r#"ring = "=0.17.14""#,
        r#"rustls = { version = "=0.23.46", default-features = false, features = ["ring", "std"] }"#,
        r#"rustls-webpki = { version = "=0.103.17", default-features = false }"#,
    ] {
        assert!(manifest.contains(needle), "missing {needle}");
    }
    assert!(!manifest.contains("serde"), "unexpected serde dependency");
    assert!(!manifest.contains("\njni"), "must use hand-written JNI without jni crate");

    let cfg =
        std::fs::read_to_string(concat!(env!("CARGO_MANIFEST_DIR"), "/.cargo/config.toml"))
            .unwrap();
    for target in [
        "x86_64-pc-windows-msvc",
        "x86_64-pc-windows-gnu",
        "x86_64-unknown-linux-gnu",
        "x86_64-linux-android",
        "x86_64-apple-darwin",
    ] {
        assert!(cfg.contains(target), "missing x86_64 serial guard target {target}");
    }
    assert!(cfg.contains(r#"curve25519_dalek_backend=\"serial\""#));

    let lib = std::fs::read_to_string(concat!(env!("CARGO_MANIFEST_DIR"), "/src/lib.rs")).unwrap();
    assert!(lib.contains("RUSTSEC-2026-0620"));
    assert!(lib.contains("curve25519_dalek_backend = \"serial\""));

    let out = Command::new(env!("CARGO"))
        .args([
            "tree",
            "-e",
            "normal",
            "--prefix",
            "none",
            "--locked",
            "--offline",
            "--manifest-path",
            concat!(env!("CARGO_MANIFEST_DIR"), "/Cargo.toml"),
        ])
        .output()
        .expect("cargo tree runs");
    assert!(out.status.success(), "{}", String::from_utf8_lossy(&out.stderr));
    let tree = String::from_utf8(out.stdout).unwrap();
    for required in [
        "curve25519-dalek v4.1.3",
        "ring v0.17.14",
        "rustls v0.23.46",
        "rustls-webpki v0.103.17",
        "zeroize v1.9.",
    ] {
        assert!(tree.contains(required), "missing {required} in:\n{tree}");
    }
    for forbidden in ["serde", "jni ", "openssl", "aws-lc"] {
        assert!(!tree.contains(forbidden), "unexpected {forbidden} in:\n{tree}");
    }
}
