#!/usr/bin/env bash
# Builds the ks-sync shared library (libks_sync.dylib / .so / .dll) for the requested target.
# On x86_64 targets, RUSTSEC-2026-0620 requires curve25519-dalek's serial backend, enforced both
# in .cargo/config.toml and at compile time in src/lib.rs.
set -euo pipefail

DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
TARGET="${1:-host}"

case "$TARGET" in
  host)
    cargo build --release --manifest-path "$DIR/Cargo.toml"
    ;;
  macos-arm64)
    cargo build --release --target aarch64-apple-darwin --manifest-path "$DIR/Cargo.toml"
    ;;
  macos-x64)
    cargo build --release --target x86_64-apple-darwin --manifest-path "$DIR/Cargo.toml"
    ;;
  windows-x64-msvc)
    cargo build --release --target x86_64-pc-windows-msvc --manifest-path "$DIR/Cargo.toml"
    ;;
  windows-x64-gnu)
    cargo build --release --target x86_64-pc-windows-gnu --manifest-path "$DIR/Cargo.toml"
    ;;
  android-arm64)
    cargo build --release --target aarch64-linux-android --manifest-path "$DIR/Cargo.toml"
    ;;
  android-x64)
    cargo build --release --target x86_64-linux-android --manifest-path "$DIR/Cargo.toml"
    ;;
  *)
    echo "Usage: $0 [host|macos-arm64|macos-x64|windows-x64-msvc|windows-x64-gnu|android-arm64|android-x64]" >&2
    exit 1
    ;;
esac
