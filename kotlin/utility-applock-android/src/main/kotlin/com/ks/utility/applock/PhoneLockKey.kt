package com.ks.utility.applock

import android.app.KeyguardManager
import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import androidx.annotation.RequiresApi
import androidx.biometric.BiometricManager.Authenticators
import androidx.biometric.BiometricPrompt
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.fragment.app.FragmentActivity
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.spec.MGF1ParameterSpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.spec.OAEPParameterSpec
import javax.crypto.spec.PSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Whether the phone's own lock can help somebody who forgot the app's PIN, pattern or password. */
public enum class PhoneLock {
    READY,

    /** The phone has no PIN, pattern or password. */
    NONE,

    /** Android 8 to 10: a key cannot be bound to one confirmation of the phone's PIN there. */
    NOT_SUPPORTED,
}

public fun phoneLock(context: Context): PhoneLock = when {
    Build.VERSION.SDK_INT < 30 -> PhoneLock.NOT_SUPPORTED
    context.getSystemService(KeyguardManager::class.java)?.isDeviceSecure == true -> PhoneLock.READY
    else -> PhoneLock.NONE
}

/** [phoneLock] for a screen: asked again when the person comes back from the phone's settings. */
@Composable
public fun rememberPhoneLock(): PhoneLock {
    val context = LocalContext.current
    val inFront = LocalWindowInfo.current.isWindowFocused
    return remember(context, inFront) { phoneLock(context) }
}

/** What [PhoneLockRecovery] needs of its key; the unit tests have another one. */
internal interface RecoverySeal {
    fun seal(plain: ByteArray): ByteArray
    fun cipherFor(box: ByteArray): BiometricCipher
    fun open(cipher: Cipher, box: ByteArray): ByteArray
    fun destroy()
}

/**
 * The Keystore key behind "Forgot PIN?": an RSA pair whose private half works once per confirmation of the
 * phone's PIN, pattern or password, or of a strong fingerprint or face. The public half seals without
 * asking, so the recovery can be prepared at a normal unlock; only Android's question can open it again.
 * Android destroys it when the phone's lock is removed. A new fingerprint does not: adding one needs the
 * phone's PIN, which opens this anyway.
 */
internal class PhoneLockKey(private val alias: String) : RecoverySeal {
    init {
        require(alias.isNotBlank()) { "The Keystore alias is blank" }
    }

    /** Seals [plain] (wiped by the caller, 190 bytes at most) with a fresh key; an older box can no longer be opened. */
    override fun seal(plain: ByteArray): ByteArray {
        if (Build.VERSION.SDK_INT < 30) throw UnsupportedOperationException("Not before Android 11")
        val public = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, PROVIDER).run {
            initialize(spec())
            generateKeyPair().public
        }
        // As a plain key: the Keystore's own form of it would ask for the confirmation on some versions.
        val key = KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(public.encoded))
        return Cipher.getInstance(TRANSFORMATION).run {
            init(Cipher.ENCRYPT_MODE, key, OAEP)
            doFinal(plain)
        }
    }

    /** Never makes a key. Only Android's clear word that the key is destroyed is [BiometricCipher.Gone]; any other failure is "not now". */
    override fun cipherFor(box: ByteArray): BiometricCipher = try {
        val key = keyStore().getKey(alias, null) as PrivateKey?
        if (key == null) {
            BiometricCipher.Gone
        } else {
            BiometricCipher.Ready(Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.DECRYPT_MODE, key, OAEP) })
        }
    } catch (_: KeyPermanentlyInvalidatedException) {
        BiometricCipher.Gone
    } catch (_: Exception) {
        BiometricCipher.Unavailable
    }

    override fun open(cipher: Cipher, box: ByteArray): ByteArray = cipher.doFinal(box)

    override fun destroy() {
        val store = keyStore()
        if (store.containsAlias(alias)) store.deleteEntry(alias)
    }

    private fun keyStore(): KeyStore = KeyStore.getInstance(PROVIDER).apply { load(null) }

    @RequiresApi(30)
    private fun spec() = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_DECRYPT)
        .setKeySize(2048)
        .setDigests(KeyProperties.DIGEST_SHA256)
        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_RSA_OAEP)
        .setUserAuthenticationRequired(true)
        .setUserAuthenticationParameters(0, KeyProperties.AUTH_DEVICE_CREDENTIAL or KeyProperties.AUTH_BIOMETRIC_STRONG)
        .setInvalidatedByBiometricEnrollment(false) // the default would silently end the recovery with a new fingerprint
        .build()

    private companion object {
        const val PROVIDER = "AndroidKeyStore"
        const val TRANSFORMATION = "RSA/ECB/OAEPWithSHA-256AndMGF1Padding"

        /** SHA-1 only inside the mask generation, the one the Keystore has on every version. */
        val OAEP = OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA1, PSource.PSpecified.DEFAULT)
    }
}

/**
 * Android's own question for the phone's PIN, pattern or password, or a strong fingerprint or face, bound to
 * [cipher] from [PhoneLockRecovery.open]. No wait or restart stands in its way: it is for somebody who
 * forgot the app's lock. Never answers [BiometricResult.SecretNeeded].
 */
public suspend fun askPhoneLock(activity: FragmentActivity, title: String, cipher: Cipher): BiometricResult = withContext(Dispatchers.Main.immediate) {
    if (Build.VERSION.SDK_INT < 30) return@withContext BiometricResult.Closed
    val info = BiometricPrompt.PromptInfo.Builder()
        .setTitle(title)
        .setAllowedAuthenticators(Authenticators.BIOMETRIC_STRONG or Authenticators.DEVICE_CREDENTIAL)
        .setConfirmationRequired(false)
        .build()
    showPrompt(activity, info, cipher)?.let { BiometricResult.Confirmed(it) } ?: BiometricResult.Closed
}
