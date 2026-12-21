---
type: Specification
title: ks-sync
description: Pairing and offline-first sync between a person's own devices with zero cloud (D73) - the design, the threat model, the zero-duplicate layer, and the dependencies waiting for the owner's approval.
tags: [sync, pairing, jpake, tls, ed25519, sqlite, security, d73]
---

# ks-sync

Decision D73 (2026-12-20): Kavach Vault, Dhan Khata and Agni Forge keep their data in step between a person's own devices (Android, macOS, Windows). Pair once with a 6-digit PIN or a QR code, then sync over Wi-Fi in under 200 ms, or to one `host:port` the person types. No server, account or cloud. Off by default. Google Play builds of Kavach Vault and Dhan Khata have no `INTERNET` permission and no ks-sync.

**State (2026-12-22):** Option A is implemented in `rust/ks-sync` (separate crate from the zero-dependency `rust/Cargo.toml`) and bridged to `kotlin/utility-sync` (`com.ks:utility-sync`): J-PAKE over ristretto255 (`ks-sync jpake 1`) with independent Python test vectors, RFC 7250 raw Ed25519 TLS 1.3, length-prefixed framing (`LARGEST_FRAME = 1 MiB`, `LARGEST_MESSAGE = 8 MiB`), coarse-grained C ABI (`ffi.rs`), and hand-written `extern "system"` JNI bridge (`jni.rs`, zero `jni` crate). `curve25519-dalek 4.1.3` forces `serial` on all `x86_64` targets (`RUSTSEC-2026-0620`). Wi-Fi discovery, auto-sync, and app screens follow.

## Parts

| Part | Where | State |
|---|---|---|
| Ids, op log, last-writer-wins, conflicts | `kotlin/utility-sync`: `SyncIds`, `SyncOp`, `SyncLog`, `SyncStore`, `MemorySyncStore` | done, tested |
| SQLite schema (`UNIQUE op_id`, `INSERT OR IGNORE`) | `SyncSchema`; the app runs it with its own driver | done, tested with the real `sqlite3` |
| PIN, tries, one run at a time, joins an hour | `SyncPin`, `PairingGuard` | done, tested |
| QR text | `PairingQr` (`kssync:1?h=…&p=…&pin=…&k=…&n=…`) | done, tested |
| J-PAKE over ristretto255, bound to TLS | `rust/ks-sync/src/jpake.rs` (port of Karya Code's reviewed `jpake.rs`, label `ks-sync jpake 1`) | done, tested against Python vectors |
| Pinned Ed25519 TLS 1.3 link, framing, limits | `rust/ks-sync/src/{tls,frame,pairing}.rs` | done, tested |
| Coarse-grained C ABI & hand-written JNI bridge | `rust/ks-sync/src/{ffi,jni}.rs`, `kotlin/utility-sync/.../KsSyncNative.kt` | done, tested end-to-end on macOS |
| Wi-Fi discovery, auto-sync, Read-Only per device | | after the link |
| The apps' screens, their tables and payloads | each app | after the link |

`utility-sync` is stdlib-only, opens no connection and is not in the `com.ks:utility` wrapper: an app that syncs adds it.

## Zero-duplicate layer 1 (D73)

- **`sync_id`:** a random UUID (version 4, lower case) given to a record once, when it is made, and kept on every device for ever (`SyncIds.newSyncId`). The app stores it in the record's row. Import and manual entry (layers 2 and 3) are the app's.
- **`op_id`:** a random UUID for each change (`SyncOp`). `ks_sync_ops.op_id` is `UNIQUE` and every op is written with `INSERT OR IGNORE` (`SyncSchema.INSERT_OP`): the same change that comes twice, after a crash, or through a third device, is stored once (`SyncResult.duplicates`).
- **Which change wins:** per record (`collection`, `sync_id`) the op with the higher Lamport `clock`, then the higher `device` id (`SyncOp.winsOver`). A local change takes the highest clock seen plus one. Every order of arrival ends with the same records on every device (tested with shuffled and repeated deliveries).
- **A delete** is an op like any other (`deleted`, empty payload), so a record deleted on one device does not come back from another.
- **Conflicts:** when two different values of one record meet, `SyncResult.conflicts` gives the kept and the replaced op. Kavach Vault keeps one card and puts the replaced secret in its password history (D73); it never makes a second card.
- **Refused:** an op from this device's own id, a malformed id, a collection name that is not `[a-z][a-z0-9_]*` (at most 64), a clock outside `1..2^48`, a payload over 1 Mi signs, or a delete with a payload. Never stored.
- The app runs `SyncLog.receive` in one transaction of its own database, encrypted as before (SQLCipher on Android; the desktop app's store).

## Pairing

Mirrors Karya Code's Connected Computers, which Neon High signed off on 2026-12-22 (`kslabs-apps/karya-code`, `crates/ks-code-connected/src/jpake.rs` and `specs/connected-computers-review.md`):

1. Each device has an Ed25519 key pair, made on first use, its private half in the app's secure store (Android Keystore-wrapped, Keychain, DPAPI).
2. The device that shows the PIN listens; the other connects. **TLS 1.3 only** (no 1.2, no tickets, no resumption, no early data), each side with its **raw Ed25519 key** (RFC 7250). While a PIN is shown, any key gets through TLS; the pairing then decides.
3. **J-PAKE** (RFC 8236) with Schnorr proofs (RFC 8235) over **ristretto255** (RFC 9496), as in `jpake.rs`:
   - the PIN becomes a scalar by SHA-512 over a label and the PIN; zero is refused;
   - each identity is the role and the public key; reflecting a side's own messages is refused (`me == other`);
   - every proof's challenge and the confirmation cover **TLS's exported keying material** (EKM, RFC 8446 7.5) and the label, so somebody in between, who has two TLS sessions, fails the confirmation;
   - **`not_neutral` on every point** that comes from outside and on every derived base (`g1+g3+g4`, `g1+g2+g3`) and on the shared point;
   - the key comes from HKDF over the shared point; key confirmation `KC_1_U` covers both rounds and the EKM; checked in constant time; the connecting side confirms first, so a wrong guess gets no confirmation back;
   - secrets are wiped after use, as far as the language allows.
4. **One guess per run:** `PairingGuard.spend` counts the try before this side sends round 2. **Three tries**, **2 minutes**, one run at a time; the typing side at most **10 an hour** for all addresses together.
5. After both confirmations each side stores the other's public key (pinned) and a 256-bit token; the listening side keeps only the token's SHA-256. Later links: TLS with the pinned keys, then the token.
6. **QR:** the same run, with the PIN and the listener's key fingerprint (`k`, SHA-256 of the public key) in the code, so the scanning side refuses any other key at once. The code is good only while the PIN is shown. See the suite's `qr-pairing` skill.
7. **Revoke** at once on either side: key and token gone, link cut, never let in again. At most 8 paired devices.

## Threat model

| Threat | Guard | Left open |
|---|---|---|
| A stranger on the Wi-Fi wants to pair | PIN shown only on request, 2 minutes, 3 runs, one guess per run (J-PAKE), 10 joins an hour on the typing side | three tries can be used up while a PIN is shown (pairing fails, nobody is let in) |
| Someone in between during pairing | J-PAKE proofs and confirmation bound to TLS's EKM; QR pins the key | a person who pairs with the wrong device on purpose |
| Listening or changing traffic later | TLS 1.3 with pinned Ed25519 keys both ways, no downgrade, no resumption | traffic analysis: who syncs with whom, when, how much |
| A copied key without the token, or a stolen list of paired devices | token beside the key; the listener keeps only hashes | a whole stolen device: revoke it from another |
| The same change twice, replayed, or from a third device | `op_id` UNIQUE, `INSERT OR IGNORE` | |
| A record made twice (two devices, import, manual) | permanent `sync_id`; layers 2 and 3 in the apps | |
| A paired device sends garbage, huge or far-future data | ops checked before storing (`SyncLog.isWellFormed`); clocks capped at 2^48 so its changes cannot stay ahead for ever; size limits on messages (with the link) | a paired device that is taken over can change or delete records: revoke; the apps' history and backups help |
| Data at rest | unchanged: the apps' encrypted databases; ks-sync stores ops inside them | |
| A Play build going online | no `INTERNET` permission and no `utility-sync` in those builds | |
| Network discovery tells others the app is there | discovery only while sync is on | as Karya Code: the service name is visible on the LAN |
| Hand-written J-PAKE | mirrors the reviewed `jpake.rs` line for line; its tests and the second implementation port with it | **a new review before release**, of the port and of the link |

## Dependencies waiting for approval

Nothing below has been added. Every option needs the owner's yes, by name and version.

**Option A (recommended): one Rust core, reused from Karya Code.** A crate `rust/ks-sync` in this repository holds the reviewed `jpake.rs` (copied, label changed to `ks-sync jpake 1`), the rustls link and the frame limits. Agni Forge (Rust) links it directly. Kavach Vault and Dhan Khata (Kotlin) call it through a small hand-written JNI surface (`extern "system"` functions; no `jni` crate), built for `arm64-v8a`, `x86_64` and the desktop targets. One reviewed protocol for three apps; the versions the owner approved for Karya Code on 2026-12-22:

| Crate | Version | Why |
|---|---|---|
| `curve25519-dalek` | `=4.1.3` (no default features; `alloc`, `precomputed-tables`, `zeroize`) | ristretto255; `serial` backend forced as in Karya Code (RUSTSEC-2026-0620) |
| `ring` | `=0.17.14` | SHA-512, HMAC-SHA256, HKDF |
| `rustls` | `=0.23.46` (no default features; `ring`, `std`) | TLS 1.3, raw public keys, EKM |
| `rustls-webpki` | `=0.103.17` | held at the approved version |
| `rustls-pki-types`, `untrusted` | as pulled by the above | |
| `zeroize` | `1.9` | wiping secrets |
| `windows-sys` | as pulled (Windows ARM) | |

The Android NDK build of the library is new work for the Kotlin apps' builds (a Gradle task that runs `cargo` through `quiet-build.sh`), and the release workflow must package the `.so` files for the GitHub Direct builds only.

**Option B: Kotlin with Bouncy Castle.** Kotlin code in `utility-sync`, no native library.

| Artifact | Version | Why |
|---|---|---|
| `org.bouncycastle:bcprov-jdk18on` | `1.82` (as ks-streamflix, approved there 2026-11-29) | J-PAKE, Ed25519, HKDF |
| `org.bouncycastle:bctls-jdk18on` | `1.82` | TLS 1.3 with Ed25519 and raw keys, and EKM: the JDK's and Android's TLS have no RFC 7250 and no EKM API, and Android's has no Ed25519 |
| `org.bouncycastle:bcutil-jdk18on` | `1.82` | needed by `bctls` |

Bouncy Castle has no ristretto255, so option B is **not** the reviewed design: J-PAKE would be its finite-field NIST 3072-bit group (as ks-streamflix's pairing), and the TLS binding would be new code. It needs its own review.

**Either way, the apps need** a desktop SQLite driver for their Mac and Windows builds (their D73 desktop port, not this module), for example `org.xerial:sqlite-jdbc` with SQLCipher, or the app's own choice. `utility-sync` itself takes the database through `SyncStore`.

## Next steps

1. Owner: option A or B, and the versions above.
2. Port and test the J-PAKE core and the link (Wrong PIN, replay, neutral and malformed elements, reflected messages, three wrong tries, closing at any moment, a second implementation as test vectors, as in Karya Code).
3. Wi-Fi discovery and auto-sync, Read-Only per device, the optional `host:port`.
4. A security review of the port before any release.
5. Kavach Vault, Dhan Khata and Agni Forge use it (their own sessions).
