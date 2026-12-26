---
type: Specification
title: App lock for Android
description: The ks-utility module kotlin/utility-applock-android - PIN and pattern pads, PBKDF2 key derivation and a stored verifier, a wait after wrong tries that a restart or a clock change does not end, the biometric prompt with its Keystore key, "Forgot PIN?" through the phone's own lock, and window protection; its threat model, storage contract and how an app adopts it.
tags: [android, security, lock, pin, pattern, biometric, compose]
---

# App lock for Android

`kotlin/utility-applock-android` (`com.ks:utility-applock-android`, package `com.ks.utility.applock`) is the part of an app's lock that is the same in every app. It was taken from KS Vault's lock (the owner, 2026-12-15, decision D58). Expected users: KS Expense Manager first, KS Vault later. It is an Android library (minSdk 26) with a Gradle build of its own, so an app that does not include it, and every plain Kotlin/JVM build, is unaffected.

`Kdf`, `SecretVerifier`, `Secrets` and `wipe()` live in the plain Kotlin module `com.ks:utility-crypto` ([Encryption standard](encryption-standard.md)), in the same package, and come with this one.

It holds no app's name, text, theme, storage, database or file format. The texts, the storage and the Keystore alias come in as parameters; colours and type come from the app's `MaterialTheme`. The app owns its lock screens, its keys and what they protect.

## What it offers
| API | What it does |
|---|---|
| `PinPad(length, onDone, labels)` | Digits 0 to 9, a row of marks and a delete key. Hands over the PIN at its last digit. No keyboard app sees the PIN |
| `PatternPad(onDone, labels, buttons)` | 3 x 3 drawn pattern; becomes `AccessiblePatternPad` while TalkBack (explore by touch) is on, or when the app passes `buttons = true` |
| `AccessiblePatternPad(onDone, labels)` | The same pattern with nine buttons, Clear and Done |
| `NoLearningKeyboard { }` | Asks the keyboard not to learn what is typed inside |
| `Secrets` | `isPin` (4 to 12 digits), `isPattern` (4 or more different dots) |
| `Kdf` | PBKDF2-HMAC-SHA256 on `Dispatchers.Default`: 600,000 rounds for a new secret, never fewer than 210,000; `newSalt` |
| `SecretVerifier` | `create` and `verify` a secret without storing it |
| `Lockout` | `attempt { }`, `status`, `reset`, `biometricAllowed`, `formatWait` |
| `BiometricKey`, `askBiometric`, `strongBiometricReady` | The Keystore key that seals the app's key, and Android's prompt bound to it |
| `PhoneLockRecovery`, `askPhoneLock`, `phoneLock`, `rememberPhoneLock` | "Forgot PIN?" through the phone's own lock ([below](#forgot-pin)) |
| `SecureWindow.protect(window)` | FLAG_SECURE, no touches through an overlay, no autofill, hidden from accessibility services that are not real accessibility tools |
| `wipe()` | Zeros a `ByteArray` or `CharArray` |

A pad's `onDone` gets a `CharArray` that the app wipes. A pattern is its dots as `'1'` to `'9'`, left to right, top to bottom; a dot passed over in a straight line is included, as on Android's own lock screen. The drawn pad follows the first finger from the dot it touches first, and keeps the gesture from a page that scrolls. **A tap, or fewer than two dots, is never handed over**, so a stray touch is not counted as a wrong try; the button pad's Done needs two dots as well.

## Wrong tries
5 wrong tries are free. The 6th starts a wait of 30 s, then 1 min, 5 min, 15 min, and 1 hour for each one after. The right secret resets the count.

- **Counted first.** `attempt` saves the try as wrong before the check runs and takes it back when the secret was right, so ending the app in the middle gives no free guess. A check that throws or is cancelled stays counted: run it in a scope that outlives a screen rotation (a view model or the app's own).
- **No wall clock.** Time is `elapsedRealtime` with `Settings.Global.BOOT_COUNT`. Setting the date forward or back changes nothing.
- **Restart.** After a restart only the time since that restart counts. Time while the phone was off is not known for certain, so it is not credited; a wait can last longer than its length, never shorter.
- **Uptime that went back** within one boot cannot happen; the whole wait starts again. Without a boot count a restart looks like this too.
- **A missing or damaged record** is the longest wait, from now, then one try per hour until the right secret.
- **Storage that cannot be read or saved**: `Unavailable`, no try at all.

Biometric unlock is allowed only after the secret was right in this boot (also when it was just set), and never during a wait. `askBiometric` checks this before and after the prompt. A biometric success does not reset the count.

## Forgot PIN
Android 11 and later. Whoever forgot the app's lock confirms the phone's own PIN, pattern or password, or a strong fingerprint or face, and then sets a new app lock. The data is as before.

- **The box is the proof, not the prompt.** `PhoneLockRecovery` keeps a copy of the app's key, or a random token of an app whose lock is only a gate, sealed by an RSA pair in the Android Keystore. The private half works once for each confirmation (`setUserAuthenticationParameters(0, AUTH_DEVICE_CREDENTIAL or AUTH_BIOMETRIC_STRONG)`, `setInvalidatedByBiometricEnrollment(false)`), and the prompt is bound to its cipher. The public half seals without asking, so the recovery can be prepared at a normal unlock.
- **A random token has its SHA-256 beside the box** (`keepDigest`), compared in constant time: nothing else could tell a wrong content. An app that seals its real key leaves this off and checks the key against its data.
- **It does not ask `Lockout.biometricAllowed()`:** it works during a wait and right after a restart, which is when it is needed.
- **Prepared by itself** at the first unlock (`afterUnlock`) when nobody decided about it yet and the phone has a lock; `RecoveryNotice.PREPARED` is there until `noticeSeen`. Once switched off it stays off, and its key is destroyed.
- **The phone's lock is removed:** Android destroys the key. `afterUnlock` switches the recovery off and leaves `PHONE_LOCK_REMOVED`. It is not made again by itself. Changing the phone's PIN keeps the key; so does a new fingerprint, because adding one needs the phone's PIN.
- **Any other Keystore or storage failure is `NOT_NOW`.** Nothing is deleted and no key is made for an old box. On Android 11 a destroyed key can look like such a failure; the recovery then does not open, and switching it off and on in the app's settings makes it new.
- **Face unlock that is not "strong"** is not accepted by the Keystore; Android asks for the PIN, pattern or password then.
- **Android 8 to 10: `NOT_SUPPORTED`.** There a key can be opened by the phone's PIN only for some seconds after any unlock of the phone, not for this one question. An opened box would not prove that the question was answered, so there is no recovery and the app says so.
- **Who can use it:** anybody who knows the phone's PIN. The app says so beside the switch, and asks for the app's lock before the switch changes.

## Threat model
Protects against a person who holds the unlocked phone and tries secrets, sets the clock, restarts the phone, ends the app, enrols their own fingerprint, or draws an overlay; against another app that reads the screen, the recents picture, autofill or the keyboard's dictionary; and against a copied verifier being weakened (a count below the floor is refused).

Does not protect against:
- **A rooted phone, or somebody who can write the app's private files** while it runs. They can put back an older record.
- **Offline guessing of a short PIN.** 4 digits are 10,000 values: whoever reads a bare verifier, or data sealed only by a key from the PIN, tries them all in well under an hour. Seal it with a Keystore key as well, so guessing needs this phone.
- **Memory.** Arrays are wiped, but Java may have copied them, and Compose's own state of a pattern being drawn is cleared, not zeroed.
- **`adb` with developer rights**, which can change the boot count.
- **Text in an app's own password field.** Compose keeps it as a `String`, which cannot be wiped. `PinPad` does not.

There is no way to skip the lock, no test switch and no debug behaviour. The inner parts that tests replace (the clock, rounds below the floor) are `internal`.

## Storage contract
Everything is in the app's storage, for this phone only: not in a backup (`noBackupFilesDir`, or excluded in the backup rules) and not synced.

| What | Rule |
|---|---|
| Lockout record (`LockoutStorage`) | One short text, not secret. `write` returns when it is on disk as a whole, and throws if it is not; `read` returns null only when there is none. Keep the text as it is |
| Verifier (`SecretVerifier`) | 57 bytes: `KSPV`, version 1, rounds (4 bytes, big-endian), salt (16), PBKDF2 output (32). Seal it with a Keystore key (`AndroidKeystoreKeyWrapper` of `file-engine-android`, or the app's own). Never use it as a key |
| Salt and rounds of a derived key (`Kdf`) | Beside what the key seals. A salt of its own, not the verifier's |
| Recovery text (`RecoveryStorage`) | One text: the box, or that it is off, the notice, and the digest where asked for. Not secret; `write` as for the lockout record |
| Biometric box (`BiometricKey.seal`) | 12-byte nonce, ciphertext, tag. Delete it when the cipher is `Gone` or biometric unlock is turned off |

An app that already seals a random key with the secret's key (AES-GCM) needs no verifier: opening the box is the check, inside `attempt`.

## How an app adopts it
`settings.gradle.kts`: `includeBuild("ks-utility/kotlin/utility-applock-android")`. `mobile/android/build.gradle.kts`: `implementation("com.ks:utility-applock-android")`. An app with Gradle dependency verification writes its `verification-metadata.xml` again. The activity must be a `FragmentActivity` (an `AppCompatActivity` is one). AndroidX Biometric asks for Fragment 1.2.5; an app that also uses activity results needs Fragment 1.3 or newer, which a current AppCompat brings. Biometric adds `USE_BIOMETRIC` and `USE_FINGERPRINT` to the merged manifest; neither asks the user anything.

```kotlin
class PrefsLockoutStorage(context: Context) : LockoutStorage {
    private val prefs = context.getSharedPreferences("lockout", Context.MODE_PRIVATE)
    override fun read(): String? = prefs.getString("record", null)
    @SuppressLint("ApplySharedPref") // on disk before the check runs
    override fun write(text: String) {
        if (!prefs.edit().putString("record", text).commit()) throw IOException("The lockout record was not saved")
    }
}

val lockout = Lockout(PrefsLockoutStorage(app), app) // one per process

// Setting the secret, entered twice by the user
val stored = SecretVerifier.create(pin)
saveSealed(stored)
lockout.reset()

// Unlocking
val result = try {
    lockout.attempt { if (SecretVerifier.verify(pin, loadSealed())) Unit else null }
} finally {
    pin.wipe()
}
when (result) {
    is Attempt.Right -> open()
    is Attempt.Wrong -> showWrong(result.triesLeft, result.waitMillis)
    is Attempt.Wait -> showWait(Lockout.formatWait(result.waitMillis))
    Attempt.Unavailable -> showLockFailed()
}
```

1. Call `SecureWindow.protect(window)` in `onCreate` before the content is set, and put the content in `NoLearningKeyboard`.
2. Put **every** check of the secret in `lockout.attempt`, also before changing it or turning biometric unlock on.
3. Call `lockout.reset()` only when a secret has just been set, or after the app erased what the old one protected. An app that moves from another lock also calls it once, after the old lock accepted the secret.
4. While waiting, pass `enabled = false` to the pad and show the countdown; announce it to TalkBack when it starts and ends, not every second.
5. Put the pads in a page that scrolls, so nothing is cut off at a large font.
6. Turning biometric unlock on: `attempt`, then `BiometricKey(alias).newCipher()`, `askBiometric`, `seal(cipher, appKey)`. Unlocking: `cipherFor(box)`, `askBiometric`, `open(cipher, box)`. The opened key is the proof; a prompt alone opens nothing.
7. When to lock (in the background, after a time) is the app's: the module has no lifecycle code.
8. "Forgot PIN?": call `afterUnlock` with the app's key (or 32 random bytes) after every unlock, and `turnOn` or `turnOff` when a lock is first chosen. On the lock screen, `open({ askPhoneLock(activity, title, it) }) { key -> ... }`; check that the key opens the app's data, let the person set a new lock, and only when that is saved call `lockout.reset()`. Backing out leaves everything locked as it was. Keep the opened key in memory only, and wipe it when the app is left. Erasing the data is a separate choice with its own question, never the first thing offered while `usable()`.

Texts come from the app's `lang/` files in English and Hindi, as functions with the numbers filled in: `PinPadLabels(entered, delete)` and `PatternPadLabels(pad, dot, dotChosen, clear, done)`. Digits are 0 to 9 in both languages.

## Accessibility
- The marks say how many digits are entered, politely and never which. Each dot button says its number and its place in the pattern.
- Every key is at least 64 dp high in the PIN pad, and dot buttons are square thirds of the pad: above 48 dp on a 320 dp wide phone. Keys grow with the font; no text has a fixed height.
- TalkBack gets pattern buttons by itself. Offer `buttons = true` as a choice for Switch Access and keyboard users.

## Tests
`./gradlew assemble lint testDebugUnitTest assembleAndroidTest` in the module (`.github/workflows/applock-android.yml`, Linux). Unit tests: every lockout rule above and the PIN pad's buffer, and every rule of the recovery with a stand-in for the Keystore (`PhoneLockRecoveryTest`); key derivation, the verifier and the PIN and pattern rules are tested in `kotlin/utility-crypto`. The workflow compiles the device tests (`src/androidTest`) but has no device.

The device tests run on an emulator or phone with `./gradlew connectedDebugAndroidTest`; run them after every change to a pad, the key or the window. First run on 2026-12-16, on an Android 16 (API 36) phone emulator: 20 tests. They cover:
- **The drawn pattern:** a fast swipe, dots known only from a move's history, a tap and a single dot, a second finger, a page that scrolls, a cancelled gesture, a pad disabled in the middle of a drawing.
- **The button pad and the PIN pad:** what they hand over, labels, wiping, no saved state, 48 dp keys.
- **Hindi at font scale 2** on a 320 dp wide phone: every line and box is measured, and a control test shows that the measurement finds a text that is cut off. `TextLayoutResult.hasVisualOverflow` read through semantics is not used: it is true for a short text that has room to spare.
- **The Keystore key and the window:** opening never makes a key, the recovery key seals freely and opens nothing without Android's question, the phone's own boot count, the window's flags.

Not exercised by any test here: the biometric prompt and the phone's PIN question (the apps test the latter on emulators), sealing and opening with a confirmed cipher, and the key's end after a new enrolment (they need an enrolled fingerprint or face: test them in the app); TalkBack itself (the labels are checked, not the speech); a real restart of the phone during a wait (unit tests use a fake clock); older Android versions than the emulator's.
