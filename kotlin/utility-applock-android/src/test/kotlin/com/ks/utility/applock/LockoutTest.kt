package com.ks.utility.applock

import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class LockoutTest {
    private class Store : LockoutStorage {
        var text: String? = null
        var readFails = false
        var writeFails = false
        override fun read() = if (readFails) throw IOException() else text
        override fun write(text: String) {
            if (writeFails) throw IOException()
            this.text = text
        }
    }

    private class Clock(var boot: Int? = 7, var uptime: Long = 1_000_000) : LockoutClock {
        override fun bootCount() = boot
        override fun elapsedRealtime() = uptime
        fun restart(uptime: Long = 5_000) {
            boot = boot?.plus(1)
            this.uptime = uptime
        }
    }

    private val store = Store()
    private val clock = Clock()

    private fun TestScope.lockout() = Lockout(store, clock, StandardTestDispatcher(testScheduler))

    /** A lockout with a secret set and [wrong] wrong tries, each made as soon as its wait is over. */
    private suspend fun TestScope.after(wrong: Int): Lockout {
        val lockout = lockout()
        lockout.reset()
        repeat(wrong) {
            (lockout.status() as? LockoutStatus.Wait)?.let { w -> clock.uptime += w.waitMillis }
            assertIs<Attempt.Wrong>(lockout.attempt { null })
        }
        return lockout
    }

    private suspend fun Lockout.wait() = (status() as LockoutStatus.Wait).waitMillis

    @Test fun schedule() {
        val minutes = 60_000L
        val expected = mapOf(0 to 0L, 5 to 0L, 6 to 30_000L, 7 to minutes, 8 to 5 * minutes, 9 to 15 * minutes, 10 to 60 * minutes, 100 to 60 * minutes)
        for ((failures, wait) in expected) assertEquals(wait, Lockout.delayAfter(failures), "after $failures")
    }

    @Test fun theFifthWrongTryIsTheLastFreeOneAndTheSixthStartsAWait() = runTest {
        val lockout = after(4)
        assertEquals(Attempt.Wrong(waitMillis = 0, triesLeft = 0), lockout.attempt { null })
        assertEquals(LockoutStatus.Open(0), lockout.status())
        assertEquals(Attempt.Wrong(waitMillis = 30_000, triesLeft = 0), lockout.attempt { null })
        var checked = false
        assertEquals(Attempt.Wait(30_000), lockout.attempt { checked = true; "key" })
        assertFalse(checked, "no check while waiting, not even of the right secret")
    }

    @Test fun theWaitCountsDownAndTheRightSecretResets() = runTest {
        val lockout = after(6)
        clock.uptime += 10_000
        assertEquals(20_000, lockout.wait())
        clock.uptime += 19_999
        assertEquals(1, lockout.wait())
        clock.uptime += 1
        assertEquals(LockoutStatus.Open(0), lockout.status())
        assertEquals("key", assertIs<Attempt.Right<String>>(lockout.attempt { "key" }).value)
        assertEquals(LockoutStatus.Open(5), lockout.status())
        assertEquals(Attempt.Wrong(0, 4), lockout.attempt { null })
    }

    @Test fun theWaitSurvivesTheEndOfTheApp() = runTest {
        after(7)
        assertEquals(60_000, lockout().wait())
    }

    @Test fun aRestartDoesNotEndTheWait() = runTest {
        val lockout = after(10)
        clock.uptime += 10 * 60_000
        clock.restart(uptime = 5_000)
        // Only the time since the restart is certain.
        assertEquals(60 * 60_000L - 5_000, lockout.wait())
        clock.restart(uptime = 2_000)
        assertEquals(60 * 60_000L - 2_000, lockout().wait())
        clock.uptime = 60 * 60_000L
        assertEquals(LockoutStatus.Open(0), lockout.status())
        // The count itself is kept.
        assertEquals(Attempt.Wrong(60 * 60_000L, 0), lockout.attempt { null })
    }

    @Test fun aRestartIsSeenWhenTheNewUptimeIsAlreadyLonger() = runTest {
        clock.uptime = 1_000
        val lockout = after(6)
        clock.restart(uptime = 3_000)
        assertEquals(27_000, lockout.wait())
    }

    @Test fun anUptimeThatWentBackStartsTheWholeWaitAgain() = runTest {
        val lockout = after(6)
        clock.uptime -= 900_000
        assertEquals(30_000, lockout.wait())
        clock.uptime += 30_000
        assertEquals(LockoutStatus.Open(0), lockout.status())
        assertFalse(lockout.biometricAllowed())
    }

    @Test fun withoutABootCountARestartStillDoesNotEndTheWait() = runTest {
        clock.boot = null
        val lockout = after(6)
        clock.uptime = 4_000
        assertEquals(30_000, lockout.wait())
    }

    @Test fun aMissingOrDamagedRecordIsTheLongestWait() = runTest {
        for (bad in listOf(null, "", "x", "0", "2;0;7;0;7", "1;0;7;0", "1;-1;7;0;7", "1;0;7;-5;7", "1;0;7;0;7;", "1;0;7;0;7\n", "1;99999999999;7;0;7", "1;0;;0;7", "1; 0;7;0;7")) {
            store.text = bad
            val lockout = lockout()
            assertEquals(60 * 60_000L, lockout.wait(), "for $bad")
            assertIs<Attempt.Wait>(lockout.attempt { "key" })
            assertFalse(lockout.biometricAllowed())
            // It ends, with one try per hour.
            clock.uptime += 60 * 60_000L
            assertEquals(Attempt.Wrong(60 * 60_000L, 0), lockout.attempt { null })
        }
    }

    @Test fun storageThatCannotBeReadAllowsNoTry() = runTest {
        val lockout = after(0)
        store.readFails = true
        assertEquals(LockoutStatus.Unavailable, lockout.status())
        assertEquals(Attempt.Unavailable, lockout.attempt { error("checked") })
        assertFalse(lockout.biometricAllowed())
        store.readFails = false
        assertEquals(LockoutStatus.Open(5), lockout.status())
    }

    @Test fun storageThatCannotBeWrittenAllowsNoTry() = runTest {
        val lockout = after(0)
        store.writeFails = true
        assertEquals(Attempt.Unavailable, lockout.attempt { error("checked") })
        assertFailsWith<IOException> { lockout.reset() }
        store.text = null
        assertEquals(LockoutStatus.Unavailable, lockout.status())
    }

    @Test fun aTryIsSavedAsWrongBeforeTheCheckRuns() = runTest {
        val lockout = after(5)
        val never = CompletableDeferred<String>()
        val job = launch { lockout.attempt { never.await() } }
        runCurrent()
        // The app is ended here: a new process finds the sixth wrong try.
        assertEquals(6, LockoutRecord.parse(store.text)?.failures)
        assertEquals(30_000, lockout().wait())
        job.cancel()
        runCurrent()
        assertEquals(30_000, lockout.wait())
    }

    @Test fun aCheckThatThrowsStaysCounted() = runTest {
        val lockout = after(0)
        assertFailsWith<VerifierUnreadableException> { lockout.attempt<String> { throw VerifierUnreadableException() } }
        assertEquals(LockoutStatus.Open(4), lockout.status())
    }

    @Test fun triesMadeTogetherAreCountedOneByOne() = runTest {
        val lockout = after(0)
        var checks = 0
        val results = List(20) { async { lockout.attempt<String> { checks++; null } } }.map { it.await() }
        assertEquals(6, checks)
        assertEquals(14, results.count { it is Attempt.Wait })
    }

    @Test fun biometricsOnlyAfterTheSecretInThisBootAndNotDuringAWait() = runTest {
        val lockout = after(0)
        assertTrue(lockout.biometricAllowed(), "the secret was just set")
        repeat(5) { lockout.attempt { null } }
        assertTrue(lockout.biometricAllowed(), "wrong tries without a wait")
        lockout.attempt { null }
        assertFalse(lockout.biometricAllowed(), "a wait is running")
        clock.uptime += 30_000
        assertTrue(lockout.biometricAllowed())
        clock.restart(uptime = 10 * 60_000)
        assertFalse(lockout.biometricAllowed(), "the phone has restarted")
        lockout.attempt { "key" }
        assertTrue(lockout.biometricAllowed())
        clock.boot = null
        assertFalse(lockout.biometricAllowed(), "no boot count")
    }

    @Test fun theRecordsTextRoundTrips() {
        for (r in listOf(LockoutRecord(0, 7, 0, 7), LockoutRecord(12, null, 123_456_789_012, null))) {
            assertEquals(r, LockoutRecord.parse(r.encode()))
        }
        assertNull(LockoutRecord.parse(null))
    }

    @Test fun aRightAttemptNeverShowsItsValue() = runTest {
        assertFalse(after(0).attempt { "the-key" }.toString().contains("the-key"))
    }

    @Test fun waitText() {
        assertEquals("0:30", Lockout.formatWait(30_000))
        assertEquals("0:01", Lockout.formatWait(1))
        assertEquals("60:00", Lockout.formatWait(60 * 60_000))
    }
}
