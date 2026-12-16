package com.ks.utility.applock

import android.view.View
import android.view.Window
import android.view.WindowManager
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith

/** The parts that need Android itself. The prompt is tested by hand: it needs an enrolled fingerprint or face. */
@RunWith(AndroidJUnit4::class)
class KeystoreAndWindowTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val key = BiometricKey("ks_applock_test")

    @After fun deleteTheKey() = key.destroy()

    @Test fun openingNeverMakesAKey() {
        key.destroy()
        assertEquals(BiometricCipher.Gone, key.cipherFor(ByteArray(60)))
        assertEquals(BiometricCipher.Gone, key.cipherFor(ByteArray(60)), "still gone: the first call made none")
        assertEquals(BiometricCipher.Gone, key.cipherFor(ByteArray(5)))
    }

    @Test fun theCipherDoesNothingWithoutThePrompt() {
        if (!strongBiometricReady(context)) {
            assertEquals(BiometricCipher.Unavailable, key.newCipher())
            return
        }
        val cipher = assertIs<BiometricCipher.Ready>(key.newCipher()).cipher
        assertTrue(runCatching { key.seal(cipher, byteArrayOf(1)) }.isFailure)
    }

    @Test fun thePhonesOwnClockAndBootCountWork() = runBlocking {
        val storage = object : LockoutStorage {
            var text: String? = null
            override fun read() = text
            override fun write(text: String) { this.text = text }
        }
        val lockout = Lockout(storage, context)
        lockout.reset()
        assertNotNull(LockoutRecord.parse(storage.text)?.boot)
        assertTrue(lockout.biometricAllowed())
        repeat(6) { lockout.attempt { null } }
        assertIs<LockoutStatus.Wait>(lockout.status())
        assertFalse(lockout.biometricAllowed())
    }

    @Test fun theWindowIsProtected() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val window: Window = android.app.Dialog(context).window!!
            SecureWindow.protect(window)
            assertTrue(window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
            assertTrue(window.decorView.filterTouchesWhenObscured)
            assertEquals(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS, window.decorView.importantForAutofill)
            if (Build.VERSION.SDK_INT >= 34) assertTrue(window.decorView.isAccessibilityDataSensitive)
        }
    }
}
