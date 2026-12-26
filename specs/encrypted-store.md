---
type: Specification
title: Encrypted store
description: The generic part of protected offline downloads - per-OS device keys, the chunked AES-256-GCM file format, the resumable writer, in-memory readers and players, the threat model and the honest limit.
tags: [crypto, aes-gcm, keystore, keychain, dpapi, downloads, file-engine, playback-engine, security]
---

# Encrypted store

Apps keep downloaded media, photos, documents and their thumbnails encrypted at rest and play or show them without writing anything decrypted to disk. First user: KS HomeHub's protected offline downloads ([ks-streamflix plan](https://github.com/kslabs-apps/griha-hub/blob/dev/specs/plan-homehub.md), section 3). This page covers only the generic part; limits, the 30-day server check, profiles and the Downloads screen are app logic.

## Where the code is

| Piece | Module | API |
|---|---|---|
| File format (`KSENC1`), readers | `kotlin/file-engine` (`com.ks.utility.file.crypto`) | `ChunkedAesGcm`: `generateKey`, `wrapKey`/`unwrapKey`, `encrypt` (stream or bytes, atomic), `openDecryptedChannel`, `openDecryptedInputStream`, `readRange`, `decryptToBytes` (path or channel), `verify`, `inspectHeader` |
| Resumable download writer | `kotlin/file-engine` | `EncryptedFileWriter`: `create`, `resume`, `write`, `flush`, `finish`, `close`, `discard`, `partPathFor`, `resumeOffset` |
| Key wrapping, desktop | `kotlin/utility-crypto` (same package; `file-engine` brings it with it) | `KeyWrapper`, `MasterKeyWrapper`, `DeviceMasterKey.openExisting`/`createNew`/`loadOrCreate`/`destroy`, `OsSecretStore.system` (`KeychainSecretStore`, `DpapiSecretStore`, `NoSecretStore`) |
| Key wrapping, Android | `kotlin/file-engine-android` (`com.ks.utility.file.crypto.android`) | `AndroidKeystoreKeyWrapper` (`wrap`, `unwrap`, `hasKey`, `deleteKey`) |
| Playback | `kotlin/playback-engine` | `EncryptedMediaSource`, `SeekableDataSource`, `ChannelSeekableDataSource` / `channelDataSourceFactory`; Media3 `SeekableEncryptedDataSource` (Android, Google TV), libVLC callback media (desktop) |

No new dependency: only the JDK's `javax.crypto` (and Android's `AndroidKeyStore` provider), the OS's own `/usr/bin/security` and Windows PowerShell ([Dependencies](dependencies.md)). Nothing here opens a network connection.

## Keys

The rules behind this section are the [encryption standard](encryption-standard.md).

Three levels, each wrapping the next:

1. **Device key, one per app and per OS user.**
   - **Android, Google TV:** an AES-256 key generated inside the Android Keystore under an alias the app chooses (`AndroidKeystoreKeyWrapper`), never exportable, hardware-backed where the device has it. No user authentication is required, so downloads play offline; `unlockedDeviceRequired = true` (Android 9+) is available to a host that wants it.
   - **macOS:** 32 random bytes in the login Keychain (generic password, service = the app's ID, account = a random UUID), written through `security -i` on standard input, never in a process's arguments.
   - **Windows:** 32 random bytes protected with DPAPI for the current user (`ProtectedData`, `CurrentUser`) through Windows PowerShell's pipes.
   - On desktop, `DeviceMasterKey.loadOrCreate(store, referenceFile)` writes only the store's reference (the Keychain account name, or the DPAPI blob) to a file in the app's private folder. It never makes a second key over one it cannot read (a locked or emptied store is an error, not a reset).
2. **File key, one per download** (`ChunkedAesGcm.generateKey`, 256-bit from `SecureRandom`), wrapped by the device key with AES-256-GCM: `0x01 | 12-byte nonce | sealed key | 16-byte tag`, 61 bytes, AAD `"KSWRAP1"` + an optional context the app passes (for example its name and a profile ID, so a key cannot be moved to another profile's record). The app stores the wrapped key with its own record of the download; ks-utility owns no storage schema.
3. **Chunk nonces,** derived from the file's random 96-bit base nonce and the chunk index (below).

Deleting a wrapped key, the device key (`AndroidKeystoreKeyWrapper.deleteKey`, `DeviceMasterKey.destroy`) or uninstalling the app (Android removes its Keystore keys) makes the files unreadable at once (crypto-shredding); the app still deletes the files.

The same code serves the file-engine's other users: the streamflix `:shared:secrets` stores are the model the desktop stores were taken from, kept generic here (`SecretToolRunner`, no app names).

## File format `KSENC1`

- **Header, 64 bytes:** `KSENC1` | version 1 | chunk size (4 KiB to 16 MiB, default 64 KiB) | flags 0 | plaintext size | 16-byte random file ID | 12-byte random base nonce | 12 reserved zero bytes.
- **Chunks:** each plaintext chunk is sealed with `AES/GCM/NoPadding` and a 128-bit tag; only the last may be shorter. Chunk `i` is at `64 + i * (chunkSize + 16)`, so a seek decrypts only the chunk it lands in.
- **Nonce:** `baseNonce[0..3] || baseNonce[4..11] XOR i` (big-endian), unique per chunk within a file; base nonce and file key are fresh per file.
- **AAD per chunk:** magic, version, chunk size, flags, file ID, base nonce, chunk index, last-chunk flag and the chunk's plaintext length. A chunk moved, swapped with another file's, flipped, or a file cut at a chunk boundary (the new last chunk was sealed as "not last") fails its tag. The file size must equal what the header promises, so a cut inside a chunk is `TRUNCATED` before any read.
- **Empty files** still have one authenticated empty chunk.

## Writing

- `ChunkedAesGcm.encrypt(input, path, key)` for whole files and small items (thumbnails: `encrypt(ByteArrayInputStream(png), thumbPath, key)`), through a sibling temporary file moved atomically.
- `EncryptedFileWriter` for downloads: bytes go to `<target>.part` one sealed chunk at a time (at most one chunk of plaintext in memory); `finish()` seals the last chunk, writes the real header, `force`s it to the device and moves the part onto the target atomically. `close()` without `finish()` keeps the part.
- **Resume:** `EncryptedFileWriter.resume(target, key)` keeps every whole chunk on disk, decrypts the last one (checks the key and the part), and reports `resumeOffset` (a multiple of the chunk size) for the app's HTTP `Range` request. Plaintext that was only in memory is fetched again.
- **No nonce reuse after a crash:** the only chunk index ever sealed twice is the one whose torn ciphertext was left on disk; the new ciphertext must begin with exactly those bytes (same plaintext and AAD give the same ciphertext, so nothing new is revealed). If the source changed, the writer fails with `RESUME_MISMATCH` before writing and closes; the app calls `discard` and starts again with a new file key. A source that now ends exactly where the part did is refused the same way.
- Apps call `flush()` every few MB and when pausing; after a power cut a chunk the OS had not written fails `verify` instead of playing wrong bytes. A part whose header was already final (a crash between the last header write and the move) is refused; the app discards it.

## Reading and playing

- `openDecryptedChannel` gives a read-only, thread-safe `SeekableByteChannel`: each read decrypts only the chunks it touches into memory, keeps one decrypted chunk cached and zeroes it when it moves on or closes. A failed tag is a `ChunkCryptoException` (an `IOException`) with `WRONG_KEY_OR_TAMPERED`; earlier chunks still read.
- `openDecryptedInputStream` for viewers that read a stream (image decoders), `decryptToBytes(path)` for thumbnails and photos (capped, default 200 MiB), `FileEngine.readEncryptedDocument` for documents, `verify` to check a finished download end to end.
- Playback: `EncryptedMediaSource(uri, title, factory = channelDataSourceFactory { open(path, key) })`, where `open` returns the `Success` value of `ChunkedAesGcm.openDecryptedChannel(path, key)` and throws on `Failure`,` with `PlayerEngine.open(source, startPositionMs)`. On Android and Google TV the Media3 `SeekableEncryptedDataSource` serves every `DataSpec` position (seek and resume); on desktop libVLC reads through `libvlc_media_new_callbacks`. External subtitles still load through the default sources.

## Policy hooks (app logic, not here)

ks-utility gives the mechanisms; the app decides when to use them:

- **The 30-day check and locking:** the app refuses to unwrap a file key (and so to open the file) while its own check says the download is locked. Nothing time-based is in ks-utility: a clock check in a library adds no protection the app does not already have.
- **Unpairing, removing a profile or the app:** delete the wrapped keys (or the device key) and the files.
- **Limits per category, free space, neutral file names, the app's private folder:** the app's.

## Threat model and honest limit

Protects against: copying the files out of the app's folder (a backup, another app, a computer the disk is moved to, a file manager on a phone without root): without the device key the files are random bytes, and any change to them is detected per chunk. Not written to disk at any time: plaintext, file keys, the device key (only its store reference).

Does **not** protect against:
- **The running app, or anything that controls it** (a debugger, an injected library): it holds the keys and the decrypted chunks in memory while playing.
- **A rooted or jailbroken Android device**, which can use the Keystore key as the app does (it still cannot export a hardware-backed key, but it can ask it to unwrap).
- **On macOS and Windows, any program running as the same OS user:** it can run `/usr/bin/security` or call DPAPI as the app does. Desktop OS user accounts are the boundary, as for every app's own saved secrets.
- **Screen recording, a camera, or audio capture.**

That is the right level for a home server: it stops casual copying out of the app; the app's release notes say so plainly.

## Security review (2026-12-14)

- **Nonce reuse:** impossible by construction within a file (index-derived nonces, each index sealed once, the torn-chunk rule above); across files a fresh random file key and base nonce per file. `MasterKeyWrapper` uses a random 96-bit nonce per wrap (far below the 2^32 limit for one key); the Android Keystore picks its own IV.
- **Tags** are checked by the JCA (`AEADBadTagException`, constant-time in OpenJDK and Conscrypt), before any plaintext is returned; the resume comparison uses `MessageDigest.isEqual`.
- **No plaintext temporary files:** the writer's part file, `encrypt`'s temporary file and every reader hold ciphertext only (tested by scanning the part and final files for a plaintext marker).
- **Zeroing:** raw key bytes are zeroed after use (`wrapKey`, `unwrapKey`, `DeviceMasterKey`), the writer's buffer after every chunk and on close, the reader's cached chunk on eviction and close. Limits: JVM `SecretKeySpec` copies and the Base64 strings passed to the Keychain and DPAPI tools cannot be wiped; the GC may have copied arrays.
- **Header fields** that are not in the AAD (plaintext size) are bound through the last-chunk flag and length in the AAD and the exact file size check.

## Tests

`kotlin/file-engine`: `ChunkedAesGcmTest` (round trips of empty, exact-multiple and multi-chunk files with seeks, wrong key, tampering, reordering, cross-file swap, truncation, wrapped keys, encrypted Markdown read in memory), `EncryptedFileWriterTest` (odd-sized writes with reads at every chunk boundary, empty and exact-multiple downloads, resume after close and after a torn chunk, refused changed source with the part file unchanged, refused short source, wrong key / tampered part / missing header on resume, tamper and truncation of finished files, no plaintext on disk, a 256 MiB stream checked by SHA-256 without holding it), `DeviceKeysTest` (wrap and unwrap only with the same master key and context, master key made once and absent from its file, destroy, a locked store never makes a second key, secrets only on the tools' pipes, the real Keychain or DPAPI with `KS_REAL_SECRET_STORE=1`: run on the owner's Mac on 2026-12-14). `kotlin/file-engine-android` builds and lints `AndroidKeystoreKeyWrapper`. `kotlin/playback-engine`: `EncryptedCallbackMediaTest` (desktop data source and libVLC callbacks), `EncryptedRangeReaderTest` (the logic of the Media3 `SeekableEncryptedDataSource`, moved to `EncryptedRangeReader` in `jvmSharedMain`, over real `KSENC1` files: a device key from a fake in-memory OS store, a wrapped file key, an odd-sized multi-chunk file from `EncryptedFileWriter`; reads from the start, inside a chunk, across chunk boundaries, from the last byte and at the end, an explicit length, a start out of range refused, a wrong key and a tampered chunk as `IOException`, close twice, no plaintext or key on disk, and a timed first open and 64 KiB read). The file engine is a test-only dependency there, included only when playback-engine builds by itself.

## Encrypted store status (2026-12-14)

Done (on `dev`, untagged):
- Format, readers, Media3 and libVLC data sources (Neon's earlier work), reviewed.
- The Media3 data source's range logic in `EncryptedRangeReader`, tested on the JVM with real files (2026-12-22, untagged).
- Resumable `EncryptedFileWriter` with the torn-chunk rule, `verify`, `openDecryptedInputStream`, `decryptToBytes(path)`, `RESUME_MISMATCH`.
- Device keys: `MasterKeyWrapper`, `DeviceMasterKey`, Keychain and DPAPI stores, `AndroidKeystoreKeyWrapper`.

Left:
- `AndroidKeystoreKeyWrapper` is compiled and linted only: run it on the Pixel and the Google TV (an instrumented check in a DEV app: wrap, unwrap, `deleteKey`, unwrap fails).
- The Media3 `SeekableEncryptedDataSource` is a thin adapter over `EncryptedRangeReader`, whose logic is tested on the JVM (2026-12-22). Still left: check seek and resume on a device with a `KSENC1` video in a DEV app.
- DPAPI through the real store on the Windows laptop (`KS_REAL_SECRET_STORE=1`, `testing-windows` skill).

Next steps:
1. HomeHub (ks-streamflix) wires it: alias or Keychain service per app, wrapped key per download in its database, `EncryptedFileWriter` in its downloader with `Range` resume, thumbnails through `encrypt`, playback through `EncryptedMediaSource`.
2. The device checks above in that DEV build.
3. Tag with the next ks-utility release after the owner's approval.

Open questions for the owner: whether `unlockedDeviceRequired` should be on for HomeHub on phones (stronger at rest, but a download cannot start or resume, and nothing can play, while the phone is locked); and whether ks-streamflix's `:shared:secrets` should move onto these generic stores (its session's call).
