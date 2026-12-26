---
type: Specification
title: Encryption standard
description: The rules every KS app follows for its keys and sealed data, what they do not protect against, the shared Kotlin module com.ks:utility-crypto that carries them out, its frozen samples, and how an app moves over to it.
tags: [crypto, security, keychain, dpapi, keystore, aes-gcm, lock, desktop, standard]
---

# Encryption standard

One set of rules for all KS apps, and one tested Kotlin module for the desktop parts. The apps share the rules and the code, never a key and never a file. Rust apps follow the rules with their own code; a Rust module comes here when a second Rust app needs it.

## The rules

**Whose key**
1. **One entry and one key per app, and per variant.** DEV and production never share one. The service name (`com.example.app`, `com.example.app.dev`) is given by the app, always: no function here has a default for it.
2. **No password for all apps, no key sent to another device.**

**Making and opening a key**
3. **Never a new key while data exists.** A new key would make the data unreadable for good.
4. **"Open the key there is" and "make a new key" are two calls.** An app with data calls only the first.
5. **An error is never "missing".** Locked store, no permission, empty or damaged file, unknown answer: stop and say so. Only a certain "there is no such file" is missing. (`Files.exists` says "no" to an error, so it is not good enough: use `isMissing`.)
6. **An empty reference is an error,** not a new start.
7. **Write, read back, compare, and only then use it or remove the old one.** This is also the order for moving a key to another place.
8. **When the reference file cannot be written, take the new entry back out of the store.** An entry left by a stop between the two steps is harmless, as nothing was sealed with it yet.

**Keeping a key secret**
9. **A key is never in a file, a log, a program's arguments or a problem journal.** On disk is only the store's reference, or the key sealed by another key.
10. **Wipe keys and secrets in `finally`.** Java may keep copies that cannot be wiped; that is no reason to leave the others.

**Stored bytes**
11. **A stored format never changes silently.** A new format gets a new name or version, reads the old one for ever, and gets a frozen sample. Sharing code is no reason to convert anybody's data.
12. **The version before must still open the data,** unless the owner decided otherwise for that release.

**The person**
13. **When a key is missing or cannot be read,** the app says: *"The key for your data cannot be read on this computer. Your data has not been changed. Unlock the computer's keychain and try again, or bring back a backup."* It does not offer a new PIN and does not count a wrong try. Starting again with empty data is a separate choice that says plainly that the old data is lost, and is made only by the person. The text is in the app's `lang/` files, in English and Hindi.
14. **No question from the system in daily use.**

## What this does not protect
**On a computer, a short PIN does not protect the data from other programs of the same person.**

- **macOS:** the Keychain entry is made with `/usr/bin/security`, so the Keychain trusts that tool, and any program of the same user can run it and gets the key without a question.
- **Windows:** DPAPI gives the key to any program of the same user.
- With that key and a copy of `lock.properties`, a program tries every PIN itself; the wait after wrong tries is only in the app. All four-digit PINs take about two minutes, all six-digit ones a few hours (measured on the owner's Mac, 2026-12-26). A long password holds, a PIN or a small pattern does not.

What does hold: files copied to another computer, a backup, or a disk taken out, without the store of this user.

**This must be solved before Kavach Vault is released for computers.** On the Mac: the Keychain straight through the Security framework, so the entry belongs to the app. On Windows: open; a key in the security chip (TPM) that limits wrong tries is a first idea, not checked. The owner decided on 2026-12-26 that the PIN stays. Neither is built in this module yet.

DPAPI also knows no service name: on Windows the entries of two apps, or of DEV and production, are apart only because their files are.

## The module `com.ks:utility-crypto`
`kotlin/utility-crypto` is plain Kotlin/JVM with a Gradle build of its own: no Android SDK, no archive library, no screen, no text, no app's name. Its one library is `kotlinx-coroutines-core`, which the moved code already used ([Dependencies](dependencies.md)).

| What | Package | Came from |
|---|---|---|
| `OsSecretStore` and its Keychain, DPAPI and "none" stores, `SecretToolRunner` | `com.ks.utility.file.crypto` | `file-engine` |
| `KeyWrapper`, `MasterKeyWrapper`, `DeviceMasterKey` | `com.ks.utility.file.crypto` | `file-engine` |
| `Kdf`, `SecretVerifier`, `Secrets`, `wipe()` | `com.ks.utility.applock` | `utility-applock-android` |
| `DesktopLock`, `Seal`, `RecordDatabase`, `writeAtomically` | `com.ks.utility.crypto` | the same files in Kavach Vault and Dhan Khata |
| `isMissing`, `createAtomically`, `KeyMissingException` | `com.ks.utility.crypto` | new |

`file-engine` and `utility-applock-android` depend on it and pass it on, with the packages and names as before: an app that takes one of them changes nothing.

**Stricter than before, with the same bytes:**
- `DeviceMasterKey` has `openExisting` and `createNew`. `loadOrCreate` stays, and makes a key only when there is certainly no reference file. A new key is read back from the store and compared before its reference is written; a reference that appeared meanwhile is never replaced.
- `DesktopLock` opens only an existing device key when unlocking. Its copies in the apps made a new one when `device.ref` was gone. It must be told how to see whether there is data (`dataExists`), and makes no new data key while there is. `isKeyLost` says so to the screen.
- A try that cannot be written down is not made. An unreadable store gives the count back exactly as it was.
- Files are on the disk before they get their name, so a power cut leaves the old file or the new one.

**`RecordDatabase` uses only the JDK's `java.sql`.** The SQLite driver (`org.xerial:sqlite-jdbc`, 12 MB with a library for every system) stays with the app that needs it; here it is for tests only.

**Not moved, on purpose:** `ChunkedAesGcm` and `EncryptedFileWriter` (they belong to the file engine and its results), `AndroidKeystoreKeyWrapper`, `BiometricKey` and `Lockout` (Android), Vault's own phone code (it holds real passwords and works), and the screens `PatternGrid`, `DesktopSettings`, `Ui` (no encryption).

## Frozen samples
`kotlin/utility-crypto/src/test/resources/samples` holds one small file of every format these parts write. They were made **before** the move, by ks-core `7721cee` and Vault `2224fb0`, with made-up keys, secrets and records:

| Sample | Format |
|---|---|
| `wrapped-key/` | `MasterKeyWrapper`, without and with a context |
| `seal/` | `Seal`, and a record of `AesGcmRecordCipher` |
| `verifier/` | `SecretVerifier` (`KSPV`) |
| `kdf/` | PBKDF2 results at 210,000 and 600,000 rounds, one with Hindi letters |
| `device-master-key/` | `DeviceMasterKey`'s reference file and the Keychain value behind it |
| `desktop-pin/`, `-pattern/`, `-password/` | `lock.properties`, `device.ref`, the Keychain value and a `data.db` with records; the pattern's lock was saved after five wrong tries |
| `tool-calls/` | the exact words to `/usr/bin/security` and to PowerShell, which decide the entry's name and its encoding |

`FrozenSamplesTest` opens them all, and `SHA256SUMS` guards the files. **A failing sample means that somebody's data would no longer open: never change or remake one.** A new format gets a new sample beside the old ones.

A real DPAPI blob cannot be a sample: only the Windows user who made it can open it. `KSENC1` files have no frozen sample yet (`file-engine`).

## Tests
`./gradlew checkKotlinAbi test assemble` in the module, on Linux and Windows (`.github/workflows/utility-crypto.yml`). `DeviceKeyFaultsTest` and `DesktopLockTest` break the store, the files and the folder at every step, and check that no new key is made and nothing is lost. The real store is used only with `KS_REAL_SECRET_STORE=1`, under a made-up name that is removed again: CI does so on Windows, on a Mac it is run by hand. All test files are in `aiDevTest` in the temp folder.

## How an app moves over
For Kavach Vault and Dhan Khata on Mac and Windows. **It belongs in the same pull request that moves the ks-core pin:** the apps compile `OsSecretStore.kt`, `Kdf.kt` and `Secrets.kt` by path from the old places, so with the new pin and without this change the desktop part does not compile. The phone app needs no change.

1. `settings.gradle.kts`: add `includeBuild("ks-utility/kotlin/utility-crypto")`.
2. `shared/desktop/build.gradle.kts`: delete the `sharedSources` task and its `srcDir` line, and add `api("com.ks:utility-crypto")`. `libs.sqlite.jdbc` stays.
3. Delete `DeviceKey.kt`, `DesktopLock.kt`, `Files.kt`, `RecordDatabase.kt` and `RecordDatabaseTest.kt`, and import `com.ks.utility.crypto.*` where they were used.
4. In `App.kt`, with the service name, the folder and the file names **unchanged**:

```kotlin
val store = OsSecretStore.system(if (dev) "com.example.app.dev" else "com.example.app")
val database = dir.resolve("data.db")
val lock = DesktopLock(
    dir.resolve("lock.properties"), store, dir.resolve("device.ref"),
    dataExists = { !isMissing(database) },
)
```

5. In the lock screen: when `lock.isKeyLost`, or `create` throws `KeyMissingException`, show the text of rule 13 and no new PIN.
6. Test with a copy of a folder made by the version before: it opens with the same secret, and `device.ref` is unchanged.
7. One app at a time, each with its own pin.
