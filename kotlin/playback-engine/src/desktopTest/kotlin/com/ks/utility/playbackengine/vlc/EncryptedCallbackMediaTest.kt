package com.ks.utility.playbackengine.vlc

import com.ks.utility.playbackengine.player.ChannelSeekableDataSource
import com.ks.utility.playbackengine.player.EncryptedMediaSource
import com.ks.utility.playbackengine.player.PlaybackStatus
import com.ks.utility.playbackengine.player.PlayerError
import com.ks.utility.playbackengine.player.SeekableDataSource
import com.ks.utility.playbackengine.player.SeekableDataSourceFactory
import com.ks.utility.playbackengine.player.channelDataSourceFactory
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.io.IOException
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class EncryptedCallbackMediaTest {
    @Test
    fun channelSeekableDataSourceReadsSeeksAndClosesCleanly() {
        val payload = ByteArray(1024) { i -> (i * 31 + 7).toByte() }
        val closed = AtomicBoolean(false)
        val channel = InMemoryChannel(payload, closed)
        val source = channelDataSourceFactory { channel }.open()

        assertEquals(payload.size.toLong(), source.length)

        val buf1 = ByteArray(128)
        assertEquals(128, source.readAt(100, buf1, 0, 128))
        assertContentEquals(payload.copyOfRange(100, 228), buf1)

        // Seek backwards and read across end of stream
        val buf2 = ByteArray(64)
        val tailRead = source.readAt(1000, buf2, 0, 64)
        assertEquals(24, tailRead)
        assertContentEquals(payload.copyOfRange(1000, 1024), buf2.copyOf(24))

        // EOF read
        assertEquals(-1, source.readAt(1024, buf2, 0, 64))

        source.close()
        assertTrue(closed.get())
    }

    @Test
    fun callbackMediaSessionHandlesJnaOpenReadSeekEofAndErrors() {
        val data = ByteArray(300) { i -> (i and 0xFF).toByte() }
        val opens = AtomicInteger(0)
        val closes = AtomicInteger(0)
        val failNextRead = AtomicBoolean(false)

        val factory = SeekableDataSourceFactory {
            opens.incrementAndGet()
            object : SeekableDataSource {
                override val length: Long = data.size.toLong()
                override fun readAt(position: Long, buffer: ByteArray, offset: Int, readLength: Int): Int {
                    if (failNextRead.get()) throw IOException("tampered chunk")
                    if (position >= data.size) return -1
                    val n = minOf(readLength, (data.size - position).toInt())
                    System.arraycopy(data, position.toInt(), buffer, offset, n)
                    return n
                }
                override fun close() {
                    closes.incrementAndGet()
                }
            }
        }

        val session = CallbackMediaSession(factory)
        val datap = Memory(Native.POINTER_SIZE.toLong()).apply { clear() }
        val sizep = Memory(8L).apply { clear() }
        assertEquals(0, session.openCb.invoke(null, datap, sizep))
        assertEquals(300L, sizep.getLong(0))
        val opaque = datap.getPointer(0)
        assertNotNull(opaque)

        // Sequential read
        val outMem = Memory(120)
        assertEquals(120L, session.readCb.invoke(opaque, outMem, SizeT(120)).toLong())
        assertContentEquals(data.copyOfRange(0, 120), outMem.getByteArray(0, 120))

        // Seek back & read
        assertEquals(0, session.seekCb.invoke(opaque, 50L))
        assertEquals(50L, session.readCb.invoke(opaque, outMem, SizeT(50)).toLong())
        assertContentEquals(data.copyOfRange(50, 100), outMem.getByteArray(0, 50))

        // Invalid seeks
        assertEquals(-1, session.seekCb.invoke(opaque, -1L))
        assertEquals(-1, session.seekCb.invoke(opaque, 301L))

        // Seek to EOF -> read returns 0 (VLC EOF convention)
        assertEquals(0, session.seekCb.invoke(opaque, 300L))
        assertEquals(0L, session.readCb.invoke(opaque, outMem, SizeT(64)).toLong())

        // Read failure marks session failed and returns -1
        assertEquals(0, session.seekCb.invoke(opaque, 0L))
        failNextRead.set(true)
        assertEquals(-1L, session.readCb.invoke(opaque, outMem, SizeT(16)).toLong())
        assertTrue(session.failed)

        session.closeCb.invoke(opaque)
        assertEquals(1, opens.get())
        assertEquals(1, closes.get())
    }

    @Test
    fun vlcPlayerEnginePlaysAndCleansUpEncryptedMediaViaCallbacks(): Unit = runBlocking {
        val data = ByteArray(4096) { it.toByte() }
        val openCount = AtomicInteger(0)
        val closeCount = AtomicInteger(0)
        val callbackMediaOpened = AtomicBoolean(false)
        val addedOptions = Collections.synchronizedList(mutableListOf<String>())
        val currentVlcState = AtomicInteger(LibVlc.STATE_NOTHING)
        val capturedOpen = AtomicReference<LibVlc.MediaOpenCallback?>(null)
        val capturedRead = AtomicReference<LibVlc.MediaReadCallback?>(null)
        val capturedSeek = AtomicReference<LibVlc.MediaSeekCallback?>(null)
        val capturedClose = AtomicReference<LibVlc.MediaCloseCallback?>(null)
        val activeHandle = AtomicReference<Pointer?>(null)

        val lib = Proxy.newProxyInstance(LibVlc::class.java.classLoader, arrayOf(LibVlc::class.java)) { _, method, args ->
            val a = args ?: emptyArray<Any?>()
            when (method.name) {
                "libvlc_media_new_callbacks" -> {
                    callbackMediaOpened.set(true)
                    capturedOpen.set(a[1] as LibVlc.MediaOpenCallback)
                    capturedRead.set(a[2] as LibVlc.MediaReadCallback)
                    capturedSeek.set(a[3] as LibVlc.MediaSeekCallback)
                    capturedClose.set(a[4] as LibVlc.MediaCloseCallback)
                    Pointer(99)
                }
                "libvlc_media_new_path", "libvlc_media_new_location" -> {
                    error("Should not open encrypted source as file/URL: ${method.name}")
                }
                "libvlc_media_add_option" -> {
                    addedOptions += a[1] as String
                    null
                }
                "libvlc_media_player_play" -> {
                    val dp = Memory(Native.POINTER_SIZE.toLong())
                    val sp = Memory(8L)
                    if (capturedOpen.get()?.invoke(null, dp, sp) == 0) {
                        activeHandle.set(dp.getPointer(0))
                        currentVlcState.set(LibVlc.STATE_PLAYING)
                    } else {
                        currentVlcState.set(LibVlc.STATE_ENDED)
                    }
                    0
                }
                "libvlc_media_player_stop" -> {
                    activeHandle.getAndSet(null)?.let { h -> capturedClose.get()?.invoke(h) }
                    currentVlcState.set(LibVlc.STATE_STOPPED)
                    0
                }
                "libvlc_media_player_get_state" -> currentVlcState.get()
                "libvlc_media_player_get_length" -> 60_000L
                "libvlc_media_player_get_time" -> 1_500L
                else -> when (method.returnType) {
                    Pointer::class.java -> if (method.name in setOf("libvlc_new", "libvlc_media_player_new")) Pointer(1) else null
                    Integer.TYPE -> 0
                    java.lang.Long.TYPE -> 0L
                    java.lang.Float.TYPE -> 0f
                    else -> null
                }
            }
        } as LibVlc

        val engine = VlcPlayerEngine.of(LoadedVlc(lib, "3.0.0", VlcLocation(File("."))))
        try {
            val trackedSource = EncryptedMediaSource(
                uri = "ksenc://offline/movie-1",
                title = "Encrypted Movie",
                mimeType = "video/x-matroska",
                factory = SeekableDataSourceFactory {
                    openCount.incrementAndGet()
                    val closedFlag = AtomicBoolean(false)
                    val inner = ChannelSeekableDataSource(InMemoryChannel(data, closedFlag))
                    object : SeekableDataSource by inner {
                        override fun close() {
                            inner.close()
                            closeCount.incrementAndGet()
                        }
                    }
                },
            )

            engine.open(trackedSource, startPositionMs = 5_000L)
            val playing = withTimeout(10_000) { engine.state.first { it.status == PlaybackStatus.Playing } }
            assertEquals("Encrypted Movie", playing.media?.title)
            assertTrue(callbackMediaOpened.get())
            assertTrue(":start-time=5.0" in addedOptions)
            assertTrue(openCount.get() >= 1)

            // Verify live read/seek callbacks work through the opened stream
            val buf = Memory(32)
            assertEquals(0, capturedSeek.get()!!.invoke(activeHandle.get(), 128L))
            assertEquals(32L, capturedRead.get()!!.invoke(activeHandle.get(), buf, SizeT(32)).toLong())
            assertContentEquals(data.copyOfRange(128, 160), buf.getByteArray(0, 32))

            engine.stop()
            withTimeout(10_000) { engine.state.first { it.status == PlaybackStatus.Idle } }
            val deadline = System.nanoTime() + 5_000_000_000L
            while (closeCount.get() == 0 && System.nanoTime() < deadline) Thread.sleep(10)
            assertTrue(closeCount.get() >= 1)

            // Retry with a failing callback source reports Error instead of Ended
            val broken = EncryptedMediaSource(
                uri = "ksenc://offline/broken",
                title = "Tampered",
                factory = SeekableDataSourceFactory { throw IOException("bad key") },
            )
            engine.open(broken)
            val err = withTimeout(10_000) { engine.state.first { it.media?.uri == broken.uri && it.status == PlaybackStatus.Error } }
            assertEquals(PlayerError.CannotOpen, err.error)
            assertFalse(err.timedOut)
        } finally {
            engine.release()
        }
    }

    private class InMemoryChannel(
        private val bytes: ByteArray,
        private val closed: AtomicBoolean,
    ) : SeekableByteChannel {
        private var pos = 0L

        override fun isOpen(): Boolean = !closed.get()
        override fun close() { closed.set(true) }
        override fun position(): Long = pos
        override fun position(newPosition: Long): SeekableByteChannel {
            pos = newPosition
            return this
        }
        override fun size(): Long = bytes.size.toLong()
        override fun read(dst: ByteBuffer): Int {
            if (pos >= bytes.size) return -1
            val n = minOf(dst.remaining(), (bytes.size - pos).toInt())
            dst.put(bytes, pos.toInt(), n)
            pos += n
            return n
        }
        override fun write(src: ByteBuffer): Int = throw UnsupportedOperationException()
        override fun truncate(size: Long): SeekableByteChannel = throw UnsupportedOperationException()
    }
}
