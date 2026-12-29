package com.ks.utility.playbackengine.vlc

import com.sun.jna.Pointer
import kotlinx.coroutines.runBlocking
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VlcLostPicturesTest {
    private class StubVlc(
        private val hasMedia: Boolean = true,
        private val statsOk: Boolean = true,
        private val lostPictures: Int = 7,
    ) {
        val ready = CountDownLatch(1)
        @Volatile var newArgs: List<String> = emptyList()

        val lib = Proxy.newProxyInstance(LibVlc::class.java.classLoader, arrayOf(LibVlc::class.java)) { _, method, args ->
            val a: Array<Any?> = args?.let { Array(it.size) { i -> it[i] } } ?: emptyArray()
            when (method.name) {
                "libvlc_new" -> {
                    @Suppress("UNCHECKED_CAST")
                    newArgs = (a[1] as? Array<String>)?.toList() ?: emptyList()
                    Pointer(1)
                }
                "libvlc_media_player_new" -> {
                    ready.countDown()
                    Pointer(2)
                }
                "libvlc_media_player_get_media" -> if (hasMedia) Pointer(3) else null
                "libvlc_media_get_stats" -> {
                    if (!statsOk) 0 else {
                        val mem = a[1] as Pointer
                        mem.setInt(9L * 4, lostPictures)
                        1
                    }
                }
                else -> when (method.returnType) {
                    Pointer::class.java -> null
                    Integer.TYPE -> 0
                    java.lang.Long.TYPE -> 0L
                    java.lang.Float.TYPE -> 0f
                    else -> null
                }
            }
        } as LibVlc

        val loaded = LoadedVlc(lib, "3.0.0", VlcLocation(File(".")))
    }

    @Test fun defaultCollectStatsOffReturnsNullEvenWhenStatsExist() = runBlocking {
        val vlc = StubVlc(hasMedia = true, statsOk = true, lostPictures = 9)
        val engine = VlcPlayerEngine.of(vlc.loaded)
        try {
            assertTrue(vlc.ready.await(10, TimeUnit.SECONDS))
            assertNull(engine.lostPictures())
        } finally {
            engine.release()
        }
    }

    @Test fun collectStatsEnabledReturnsExactLostPictures() = runBlocking {
        val vlc = StubVlc(hasMedia = true, statsOk = true, lostPictures = 12)
        val engine = VlcPlayerEngine.of(vlc.loaded, collectStats = true)
        try {
            assertTrue(vlc.ready.await(10, TimeUnit.SECONDS))
            assertEquals(12, engine.lostPictures())
            assertTrue(VlcPlayerEngine.STATS_ARG !in vlc.newArgs, "STATS_ARG is internal switch mapped via vlcArgs(withStats = true)")
            assertTrue("--no-stats" !in vlc.newArgs)
        } finally {
            engine.release()
        }
    }

    @Test fun collectStatsEnabledReturnsNullWhenUnavailableOrNoMedia() = runBlocking {
        val noMedia = StubVlc(hasMedia = false, statsOk = true, lostPictures = 5)
        val engineNoMedia = VlcPlayerEngine.of(noMedia.loaded, collectStats = true)
        try {
            assertTrue(noMedia.ready.await(10, TimeUnit.SECONDS))
            assertNull(engineNoMedia.lostPictures())
        } finally {
            engineNoMedia.release()
        }

        val failedStats = StubVlc(hasMedia = true, statsOk = false, lostPictures = 5)
        val engineFailedStats = VlcPlayerEngine.of(failedStats.loaded, collectStats = true)
        try {
            assertTrue(failedStats.ready.await(10, TimeUnit.SECONDS))
            assertNull(engineFailedStats.lostPictures())
        } finally {
            engineFailedStats.release()
        }
    }
}
