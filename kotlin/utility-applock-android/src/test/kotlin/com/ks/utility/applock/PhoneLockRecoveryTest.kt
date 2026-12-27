package com.ks.utility.applock

import java.io.IOException
import javax.crypto.Cipher
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest

class PhoneLockRecoveryTest {
    private class Store : RecoveryStorage {
        var text: String? = null
        var readFails = false
        var writeFails = false
        var writes = 0
        override fun read() = if (readFails) throw IOException() else text
        override fun write(text: String) {
            if (writeFails) throw IOException()
            writes++
            this.text = text
        }
    }

    /** One key at a time, as in the Keystore; a box names its key. */
    private class Seal : RecoverySeal {
        var key: Byte? = null
        var made = 0
        var fails = false
        var destroyFails = false
        var confirmed = false
        override fun seal(plain: ByteArray): ByteArray {
            if (fails) error("Keystore")
            key = (++made).toByte()
            return byteArrayOf(key!!) + plain
        }
        override fun cipherFor(box: ByteArray) = when {
            fails -> BiometricCipher.Unavailable
            key != box[0] -> BiometricCipher.Gone
            else -> BiometricCipher.Ready(Cipher.getInstance("AES/GCM/NoPadding"))
        }
        override fun open(cipher: Cipher, box: ByteArray): ByteArray {
            check(confirmed && !fails) { "not confirmed" }
            return box.copyOfRange(1, box.size)
        }
        override fun destroy() {
            if (fails || destroyFails) error("Keystore")
            key = null
        }
    }

    private val store = Store()
    private val seal = Seal()
    private var phone = PhoneLock.READY
    private val secret = ByteArray(32) { it.toByte() }

    /** A start of the app. */
    private fun recovery() = PhoneLockRecovery(store, seal, { phone }, Dispatchers.Unconfined)

    private suspend fun PhoneLockRecovery.opened(): ByteArray? {
        var content: ByteArray? = null
        val result = open({ seal.confirmed = true; BiometricResult.Confirmed(it) }) { content = it.copyOf() }
        assertEquals(result == RecoveryResult.OPENED, content != null)
        return content
    }

    @Test fun aLockFromBeforeIsPreparedAtTheNextUnlockAndSaysSoOnce() = runTest {
        val first = recovery()
        assertFalse(first.usable())
        first.afterUnlock(secret)
        assertEquals(RecoveryState(on = true, RecoveryNotice.PREPARED), first.state.value)
        val next = recovery()
        assertEquals(RecoveryNotice.PREPARED, next.state.value.notice, "told until it was seen")
        next.noticeSeen()
        next.afterUnlock(secret)
        assertEquals(RecoveryState(on = true, null), recovery().state.value)
        assertEquals(1, seal.made, "one key only")
        assertContentEquals(secret, recovery().opened())
    }

    @Test fun switchedOffStaysOffAndItsKeyIsGone() = runTest {
        val r = recovery()
        assertTrue(r.turnOn(secret))
        val box = store.text
        assertTrue(r.turnOff())
        assertNull(seal.key)
        r.afterUnlock(secret)
        assertEquals(RecoveryState(on = false, null), recovery().state.value)
        assertEquals(RecoveryResult.GONE, r.open({ error("asked") }) { error("opened") })
        // The old box put back opens nothing.
        store.text = box
        assertEquals(RecoveryResult.GONE, recovery().open({ error("asked") }) { error("opened") })
    }

    @Test fun switchedOffIsOffAlsoWhenItsKeyIsNotGoneYetAndTheKeyGoesAtTheNextUnlock() = runTest {
        val r = recovery()
        r.turnOn(secret)
        seal.destroyFails = true
        assertTrue(r.turnOff(), "it is off, so there is nothing to try again")
        assertEquals(RecoveryState(on = false, null), r.state.value)
        assertEquals(RecoveryResult.GONE, r.open({ error("asked") }) { error("opened") })
        assertEquals(RecoveryResult.GONE, recovery().open({ error("asked") }) { error("opened") })
        r.afterUnlock(secret)
        assertEquals(1, seal.key?.toInt(), "still there")
        seal.destroyFails = false
        recovery().afterUnlock(secret)
        assertNull(seal.key)
        assertEquals(RecoveryState(on = false, null), recovery().state.value)
        assertEquals(1, seal.made)
    }

    @Test fun switchingOffThatWasNotSavedSaysSo() = runTest {
        val r = recovery()
        r.turnOn(secret)
        store.writeFails = true
        assertFalse(r.turnOff())
        assertEquals(RecoveryResult.GONE, r.open({ error("asked") }) { error("opened") }, "its key is gone all the same")
        store.writeFails = false
        assertTrue(r.turnOff())
        assertFalse(recovery().state.value.on)
    }

    @Test fun withoutThePhonesConfirmationNothingOpens() = runTest {
        val r = recovery()
        r.turnOn(secret)
        assertEquals(RecoveryResult.CLOSED, r.open({ BiometricResult.Closed }) { error("opened") })
        // A prompt that says yes without the Keystore's word is nothing.
        assertEquals(RecoveryResult.NOT_NOW, r.open({ BiometricResult.Confirmed(it) }) { error("opened") })
        assertTrue(r.state.value.on)
    }

    @Test fun theContentIsWipedAfterUse() = runTest {
        val r = recovery()
        r.turnOn(secret)
        seal.confirmed = true
        lateinit var kept: ByteArray
        r.open({ BiometricResult.Confirmed(it) }) { kept = it }
        assertTrue(kept.all { it == 0.toByte() })
    }

    @Test fun aRemovedPhoneLockSwitchesItOffAndSaysSo() = runTest {
        val removed = recovery()
        removed.turnOn(secret)
        phone = PhoneLock.NONE
        assertFalse(removed.usable())
        assertEquals(RecoveryResult.GONE, removed.open({ error("asked") }) { error("opened") })
        removed.afterUnlock(secret)
        assertEquals(RecoveryState(on = false, RecoveryNotice.PHONE_LOCK_REMOVED), recovery().state.value)

        // Removed and set again before the next unlock: the key is gone, and it is not made again by itself.
        phone = PhoneLock.READY
        val r = recovery()
        r.turnOn(secret)
        seal.key = null
        val made = seal.made
        r.afterUnlock(secret)
        assertEquals(RecoveryState(on = false, RecoveryNotice.PHONE_LOCK_REMOVED), r.state.value)
        r.noticeSeen()
        r.afterUnlock(secret)
        assertEquals(RecoveryState(on = false, null), r.state.value)
        assertEquals(made, seal.made)
    }

    @Test fun aKeystoreOrStorageErrorMeansNotNow() = runTest {
        val r = recovery()
        r.turnOn(secret)
        val text = store.text
        seal.fails = true
        r.afterUnlock(secret)
        assertEquals(RecoveryResult.NOT_NOW, r.open({ error("asked") }) { error("opened") })
        seal.fails = false
        store.readFails = true
        r.afterUnlock(secret)
        assertEquals(RecoveryResult.NOT_NOW, r.open({ error("asked") }) { error("opened") })
        store.readFails = false
        assertEquals(text, store.text)
        assertEquals(1, seal.made)
        assertContentEquals(secret, r.opened())
    }

    @Test fun whatCannotBeSavedIsOff() = runTest {
        store.writeFails = true
        val r = recovery()
        r.afterUnlock(secret)
        assertFalse(r.state.value.on)
        assertFalse(r.turnOn(secret))
        assertNull(seal.key)
        store.writeFails = false
        seal.fails = true
        r.afterUnlock(secret)
        assertNull(store.text, "still nobody's decision, so the next unlock tries again")
        seal.fails = false
        r.afterUnlock(secret)
        assertTrue(r.state.value.on)
    }

    @Test fun aPhoneWithoutALockOrAnOlderAndroidDecidesNothing() = runTest {
        for (none in listOf(PhoneLock.NONE, PhoneLock.NOT_SUPPORTED)) {
            phone = none
            val r = recovery()
            r.afterUnlock(secret)
            assertFalse(r.turnOn(secret))
            assertFalse(r.usable())
        }
        assertEquals(0, store.writes)
    }

    /** The app may end after the key was made and before the box was saved, or after the key was destroyed. */
    @Test fun aStopBetweenTheStepsLeavesItOffOrUndecided() = runTest {
        seal.seal(secret)
        assertFalse(recovery().usable())
        recovery().afterUnlock(secret)
        assertContentEquals(secret, recovery().opened())
        seal.destroy()
        assertEquals(RecoveryResult.GONE, recovery().open({ error("asked") }) { error("opened") })
        recovery().afterUnlock(secret)
        assertFalse(recovery().state.value.on)
    }

    @Test fun withADigestOnlyTheSameContentOpens() = runTest {
        fun recovery() = PhoneLockRecovery(store, seal, { phone }, Dispatchers.Unconfined, keepDigest = true)
        assertTrue(recovery().turnOn(secret))
        assertContentEquals(secret, recovery().opened())
        recovery().noticeSeen()
        assertContentEquals(secret, recovery().opened())
        val saved = store.text!!
        val other = RecoveryRecord(byteArrayOf(seal.key!!) + ByteArray(32), null, RecoveryRecord.parse(saved).digest)
        for (text in listOf(other.encode(), saved.substringBeforeLast(';') + ";-")) {
            store.text = text
            assertNull(recovery().opened())
        }
        store.text = null
        PhoneLockRecovery(store, seal, { phone }, Dispatchers.Unconfined).turnOn(secret)
        assertNull(RecoveryRecord.parse(store.text!!).digest, "only where it is asked for")
    }

    @Test fun aDamagedTextIsOff() = runTest {
        for (bad in listOf("", "2;AAAA;-;-", "1;%%%;-;-", "1;-;-;-", "1;AAAA;-", "rubbish")) {
            store.text = bad
            val r = recovery()
            assertEquals(RecoveryState(on = false, null), r.state.value)
            r.afterUnlock(secret)
            assertEquals(0, seal.made)
        }
    }
}
