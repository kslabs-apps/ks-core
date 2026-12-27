package com.ks.utility.applock

import android.content.Context
import android.content.ContextWrapper
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import javax.crypto.Cipher
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

/** True when the phone has a strong (class 3) fingerprint or face enrolled. */
public fun strongBiometricReady(context: Context): Boolean =
    BiometricManager.from(context).canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG) == BiometricManager.BIOMETRIC_SUCCESS

/** The activity a composable's context belongs to, for [askBiometric]. */
public tailrec fun Context.findFragmentActivity(): FragmentActivity? = when (this) {
    is FragmentActivity -> this
    is ContextWrapper -> baseContext.findFragmentActivity()
    else -> null
}

public sealed interface BiometricResult {
    /** The check succeeded; [cipher] now works once, with [BiometricKey.seal] or [BiometricKey.open]. */
    public class Confirmed internal constructor(public val cipher: Cipher) : BiometricResult

    /** The PIN or pattern is needed first: the phone has restarted, or a wait is running ([Lockout.biometricAllowed]). */
    public data object SecretNeeded : BiometricResult

    /** The prompt closed without success: cancelled, the other button, too many tries. */
    public data object Closed : BiometricResult
}

/**
 * Shows Android's biometric prompt bound to [cipher] (strong biometrics only), with [title] and the
 * [negative] button's text from the app. [lockout] is asked before the prompt and again after it.
 * Cancelling the coroutine closes the prompt. A success does not reset the count of wrong tries.
 */
public suspend fun askBiometric(
    activity: FragmentActivity,
    title: String,
    negative: String,
    cipher: Cipher,
    lockout: Lockout,
): BiometricResult = withContext(Dispatchers.Main.immediate) {
    if (!lockout.biometricAllowed()) return@withContext BiometricResult.SecretNeeded
    val info = BiometricPrompt.PromptInfo.Builder()
        .setTitle(title)
        .setNegativeButtonText(negative)
        .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
        .setConfirmationRequired(false)
        .build()
    val confirmed = showPrompt(activity, info, cipher)
    when {
        confirmed == null -> BiometricResult.Closed
        !lockout.biometricAllowed() -> BiometricResult.SecretNeeded
        else -> BiometricResult.Confirmed(confirmed)
    }
}

/** Android's prompt bound to [cipher], on the main thread; the confirmed cipher, or null when it closed without success. */
internal suspend fun showPrompt(activity: FragmentActivity, info: BiometricPrompt.PromptInfo, cipher: Cipher): Cipher? {
    // AndroidX shows no prompt then and calls nobody back.
    if (activity.isFinishing || activity.supportFragmentManager.isStateSaved) return null
    return suspendCancellableCoroutine { waiting ->
        val executor = ContextCompat.getMainExecutor(activity)
        val prompt = BiometricPrompt(
            activity,
            executor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) = end(result.cryptoObject?.cipher)

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) = end(null)

                private fun end(cipher: Cipher?) {
                    if (waiting.isActive) waiting.resume(cipher)
                }
            },
        )
        waiting.invokeOnCancellation { executor.execute { prompt.cancelAuthentication() } }
        prompt.authenticate(info, BiometricPrompt.CryptoObject(cipher))
    }
}
