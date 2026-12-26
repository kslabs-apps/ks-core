package com.ks.utility.playbackengine.vlc

import com.ks.utility.playbackengine.player.MediaRef
import com.ks.utility.playbackengine.player.PlaybackStatus
import com.ks.utility.playbackengine.player.PlayerError
import com.ks.utility.playbackengine.player.ServerPin
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The engine's own order of things, with a stand-in for libVLC: no VLC and no media needed. */
class VlcEngineLifecycleTest {
    /** Answers every call with nothing; [on] says otherwise for a call by name. */
    private class FakeVlc(private val on: (String, Array<Any?>) -> Any? = { _, _ -> null }) {
        val stops = AtomicInteger()
        @Volatile var format: LibVlc.FormatCallback? = null
        @Volatile var lockFrame: LibVlc.LockCallback? = null

        val lib = Proxy.newProxyInstance(LibVlc::class.java.classLoader, arrayOf(LibVlc::class.java)) { _, method, args ->
            val a: Array<Any?> = args?.let { Array(it.size) { i -> it[i] } } ?: emptyArray()
            when (method.name) {
                "libvlc_video_set_format_callbacks" -> format = a[1] as LibVlc.FormatCallback
                "libvlc_video_set_callbacks" -> lockFrame = a[1] as LibVlc.LockCallback
                "libvlc_media_player_stop" -> stops.incrementAndGet()
            }
            on(method.name, a) ?: when (method.returnType) {
                Pointer::class.java -> if (method.name in setOf("libvlc_new", "libvlc_media_player_new", "libvlc_media_new_location", "libvlc_media_new_path")) Pointer(1) else null
                Integer.TYPE -> 0
                java.lang.Long.TYPE -> 0L
                java.lang.Float.TYPE -> 0f
                else -> null
            }
        } as LibVlc

        val loaded = LoadedVlc(lib, "3.0.0", VlcLocation(File(".")))
    }

    private fun until(what: String, test: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!test()) {
            check(System.nanoTime() < end) { "Timed out waiting for $what" }
            Thread.sleep(5)
        }
    }

    @Test fun stopKeepsTheFrameBuffersUntilLibVlcHasStopped() {
        val stopping = CountDownLatch(1)
        val mayStop = CountDownLatch(1)
        val block = java.util.concurrent.atomic.AtomicBoolean()
        val vlc = FakeVlc { name, _ ->
            if (name == "libvlc_media_player_stop" && block.get()) {
                stopping.countDown()
                mayStop.await(10, TimeUnit.SECONDS)
            }
            null
        }
        val engine = VlcPlayerEngine.of(vlc.loaded)
        try {
            until("the callbacks") { vlc.format != null && vlc.lockFrame != null }
            val chroma = Memory(4).apply { write(0, "I420".toByteArray(), 0, 4) }
            fun sizes(v: Int) = Memory(24).apply { clear(); setInt(0, v); setInt(16, v) }
            vlc.format!!.invoke(null, chroma, sizes(64), sizes(32), Memory(12), Memory(12))
            assertEquals(64, engine.frames.width)
            block.set(true)

            engine.stop()
            assertTrue(stopping.await(10, TimeUnit.SECONDS), "libVLC was not asked to stop")
            // libVLC has not stopped yet: it may still decode into a buffer.
            assertTrue(engine.frames.holdsBuffers, "the buffers were freed while libVLC could write to them")
            assertEquals(0, engine.frames.width)
            assertNull(engine.frames.frameToDraw())
            val planes = Memory(3L * Native.POINTER_SIZE)
            vlc.lockFrame!!.invoke(null, planes)
            assertNotNull(planes.getPointer(0))

            mayStop.countDown()
            until("the buffers to be freed") { !engine.frames.holdsBuffers }
        } finally {
            mayStop.countDown()
            engine.release()
        }
    }

    @Test fun aStreamThatStaysOpeningIsReportedAsTimedOut(): Unit = runBlocking {
        val vlc = FakeVlc { name, _ -> if (name == "libvlc_media_player_get_state") LibVlc.STATE_OPENING else null }
        val engine = VlcPlayerEngine.of(vlc.loaded, openTimeoutMs = 300)
        try {
            engine.open(MediaRef("http://127.0.0.1:9/never.m3u8", "stalls"))
            val state = withTimeout(15_000) { engine.state.first { it.status == PlaybackStatus.Error } }
            assertEquals(PlayerError.Network, state.error)
            assertTrue(state.timedOut)
            assertFalse(state.buffering)
            until("libVLC to be stopped") { vlc.stops.get() >= 2 }
            // The error stays, and the next media starts afresh.
            Thread.sleep(500)
            assertEquals(PlaybackStatus.Error, engine.state.value.status)
            engine.open(MediaRef("http://127.0.0.1:9/next.m3u8", "next"))
            assertFalse(engine.state.value.timedOut)
            assertEquals(PlaybackStatus.Opening, engine.state.value.status)
        } finally {
            engine.release()
        }
    }

    @Test fun aLocalFileHasNoOpeningLimit(): Unit = runBlocking {
        val vlc = FakeVlc { name, _ -> if (name == "libvlc_media_player_get_state") LibVlc.STATE_OPENING else null }
        val engine = VlcPlayerEngine.of(vlc.loaded, openTimeoutMs = 50)
        try {
            engine.open(MediaRef(File("film.mkv").toURI().toString(), "slow disk"))
            Thread.sleep(800)
            assertEquals(PlaybackStatus.Opening, engine.state.value.status)
            assertNull(engine.state.value.error)
        } finally {
            engine.release()
        }
    }

    @Test fun watchdogFiresOffThreadWhenLibVlcExecutorIsBlockedDuringOpen(): Unit = runBlocking {
        val stopEntered = CountDownLatch(1)
        val allowStopToReturn = CountDownLatch(1)
        val unblockCalls = AtomicInteger(0)
        val vlc = FakeVlc { name, _ ->
            if (name == "libvlc_media_player_stop") {
                stopEntered.countDown()
                allowStopToReturn.await(10, TimeUnit.SECONDS)
            }
            null
        }
        val engine = VlcPlayerEngine.of(
            vlc.loaded,
            openTimeoutMs = 150,
            onOpenTimeout = { unblockCalls.incrementAndGet() },
        )
        try {
            engine.open(MediaRef("http://127.0.0.1:9/blocked.m3u8", "blocked"))
            assertTrue(stopEntered.await(10, TimeUnit.SECONDS), "libVLC stop was never entered")

            // Even though the libVLC executor thread is still blocked in stop(), the off-thread watchdog fires.
            val state = withTimeout(5_000) { engine.state.first { it.status == PlaybackStatus.Error } }
            assertEquals(PlayerError.Network, state.error)
            assertTrue(state.timedOut)
            assertFalse(state.buffering)
            until("watchdog unblock hook") { unblockCalls.get() == 1 }
            assertEquals(1, allowStopToReturn.count, "libVLC stop should still be blocked when watchdog fired")
        } finally {
            allowStopToReturn.countDown()
            engine.release()
        }
    }

    @Test fun cancellingOrReplacingOpenPreventsStaleWatchdogFiring(): Unit = runBlocking {
        val unblockCalls = AtomicInteger(0)
        val currentState = AtomicInteger(LibVlc.STATE_OPENING)
        val vlc = FakeVlc { name, _ ->
            if (name == "libvlc_media_player_get_state") currentState.get() else null
        }
        val engine = VlcPlayerEngine.of(
            vlc.loaded,
            openTimeoutMs = 200,
            onOpenTimeout = { unblockCalls.incrementAndGet() },
        )
        try {
            // Case 1: stop() cancels the pending watchdog.
            engine.open(MediaRef("http://127.0.0.1:9/first.m3u8", "first"))
            engine.stop()
            Thread.sleep(350)
            assertEquals(PlaybackStatus.Idle, engine.state.value.status)
            assertFalse(engine.state.value.timedOut)
            assertEquals(0, unblockCalls.get())

            // Case 2: reaching Playing cancels/prevents the watchdog from overwriting state.
            currentState.set(LibVlc.STATE_PLAYING)
            engine.open(MediaRef("http://127.0.0.1:9/second.m3u8", "second"))
            withTimeout(5_000) { engine.state.first { it.status == PlaybackStatus.Playing } }
            Thread.sleep(350)
            assertEquals(PlaybackStatus.Playing, engine.state.value.status)
            assertFalse(engine.state.value.timedOut)
            assertEquals(0, unblockCalls.get())
        } finally {
            engine.release()
        }
    }

    @Test fun recoveryAfterTimeoutTransitionsToPlayingAndStaleTimeoutKeepsNewProxyOpen(): Unit = runBlocking {
        val stopEntered = CountDownLatch(1)
        val allowStopToReturn = CountDownLatch(1)
        val blockStop = java.util.concurrent.atomic.AtomicBoolean(true)
        val currentState = AtomicInteger(LibVlc.STATE_OPENING)
        val unblockCalls = AtomicInteger(0)
        val vlc = FakeVlc { name, _ ->
            when (name) {
                "libvlc_media_player_stop" -> if (blockStop.get()) {
                    stopEntered.countDown()
                    allowStopToReturn.await(10, TimeUnit.SECONDS)
                }
                "libvlc_media_player_get_state" -> return@FakeVlc currentState.get()
            }
            null
        }
        val engine = VlcPlayerEngine.of(
            vlc.loaded,
            openTimeoutMs = 150,
            onOpenTimeout = { unblockCalls.incrementAndGet() },
        )
        try {
            // Generation 1 blocks inside libvlc_media_player_stop and trips the off-thread watchdog.
            engine.open(MediaRef("http://127.0.0.1:9/blocked.m3u8", "blocked"))
            val gen1 = engine.currentOpenGeneration()
            assertTrue(stopEntered.await(10, TimeUnit.SECONDS), "libVLC stop was never entered")

            val timedOutState = withTimeout(5_000) { engine.state.first { it.status == PlaybackStatus.Error } }
            assertEquals(PlayerError.Network, timedOutState.error)
            assertTrue(timedOutState.timedOut)
            until("watchdog unblock hook") { unblockCalls.get() == 1 }

            // Release the blocked stop and open a new pinned stream as generation 2.
            blockStop.set(false)
            allowStopToReturn.countDown()
            currentState.set(LibVlc.STATE_PLAYING)
            val pins = setOf(ServerPin("0".repeat(64)))
            engine.open(MediaRef("https://127.0.0.1:9/recovered.m3u8", "recovered", serverPins = pins))
            val gen2 = engine.currentOpenGeneration()
            assertTrue(gen2 > gen1, "second open must advance generation")

            withTimeout(5_000) { engine.state.first { it.status == PlaybackStatus.Playing } }
            until("generation 2 proxy installed") { engine.currentProxyGeneration() == gen2 }

            // A late timeout or generation-scoped proxy close from generation 1 must not touch generation 2.
            engine.onOpenTimeout(gen1)
            engine.closeProxy(forGeneration = gen1)
            assertEquals(gen2, engine.currentProxyGeneration(), "stale gen1 timeout must not close gen2 proxy")
            assertEquals(PlaybackStatus.Playing, engine.state.value.status)
            assertFalse(engine.state.value.timedOut)
            assertEquals(1, unblockCalls.get())
        } finally {
            blockStop.set(false)
            allowStopToReturn.countDown()
            engine.release()
        }
    }

    /**
     * [next] is opened while a look at the playing item is under way (the look asks for the volume when
     * the item begins to play), and libVLC then hangs in the stop before [next].
     */
    private fun timesOutAfterASwitchDuringALook(next: MediaRef): Unit = runBlocking {
        val hang = CountDownLatch(1)
        val switched = java.util.concurrent.atomic.AtomicBoolean(false)
        lateinit var engine: VlcPlayerEngine
        val vlc = FakeVlc { name, _ ->
            when (name) {
                "libvlc_media_player_get_state" -> LibVlc.STATE_PLAYING
                "libvlc_audio_set_volume" -> { if (switched.compareAndSet(false, true)) engine.open(next); null }
                "libvlc_media_player_stop" -> { if (switched.get()) hang.await(20, TimeUnit.SECONDS); null }
                else -> null
            }
        }
        engine = VlcPlayerEngine.of(vlc.loaded, openTimeoutMs = 300)
        try {
            engine.open(FIRST)
            until("the switch") { switched.get() }
            val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!engine.state.value.timedOut && System.nanoTime() < end) Thread.sleep(5)
            val state = engine.state.value
            assertEquals(PlaybackStatus.Error, state.status, "the new stream has no time limit any more")
            assertTrue(state.timedOut)
            assertEquals(next, state.media)
        } finally {
            hang.countDown()
            engine.release()
        }
    }

    // issue: KU-085
    @Test fun aStreamOpenedWhileThePlayingOneIsLookedAtKeepsItsTimeLimit() =
        timesOutAfterASwitchDuringALook(MediaRef("http://127.0.0.1:9/second.m3u8", "second"))

    // issue: KU-085
    @Test fun theSameStreamOpenedAgainMeanwhileIsNotCalledPlaying() = timesOutAfterASwitchDuringALook(FIRST)

    private companion object {
        val FIRST = MediaRef("http://127.0.0.1:9/first.m3u8", "first")
    }
}
