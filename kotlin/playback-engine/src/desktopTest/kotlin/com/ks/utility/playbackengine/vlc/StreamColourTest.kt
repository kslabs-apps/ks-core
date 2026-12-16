package com.ks.utility.playbackengine.vlc

import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** HDR is recognised over http as it is in a file, from a server on this computer. */
class StreamColourTest {
    private val server = HttpServer.create(InetSocketAddress(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), 0), 0).apply { start() }
    private val base = "http://127.0.0.1:${server.address.port}"
    private val asked = mutableListOf<String>()

    @AfterTest fun close() = server.stop(0)

    private fun serve(path: String, bytes: ByteArray, ranges: Boolean = true) {
        server.createContext(path) { exchange ->
            val range = exchange.requestHeaders.getFirst("Range")
            synchronized(asked) { asked += "$path $range" }
            val wanted = range?.removePrefix("bytes=")?.split('-')
            runCatching {
                if (ranges && wanted != null) {
                    val from = wanted[0].toInt()
                    val to = minOf(wanted[1].toInt(), bytes.size - 1)
                    exchange.responseHeaders.add("Content-Range", "bytes $from-$to/${bytes.size}")
                    exchange.sendResponseHeaders(206, (to - from + 1).toLong())
                    exchange.responseBody.write(bytes, from, to - from + 1)
                } else {
                    exchange.sendResponseHeaders(200, bytes.size.toLong())
                    exchange.responseBody.write(bytes)
                }
                exchange.responseBody.close()
            }
            exchange.close()
        }
    }

    private fun u16(v: Int) = byteArrayOf((v shr 8).toByte(), v.toByte())
    private fun u32(v: Long) = byteArrayOf((v shr 24).toByte(), (v shr 16).toByte(), (v shr 8).toByte(), v.toByte())
    private fun box(type: String, vararg body: ByteArray): ByteArray {
        val payload = body.fold(ByteArray(0)) { a, b -> a + b }
        return u32(8L + payload.size) + type.toByteArray() + payload
    }

    private val colr = box("colr", "nclx".toByteArray(), u16(9), u16(16), u16(9), byteArrayOf(0))
    private val moov = box("moov", box("trak", box("mdia", box("minf", box("stbl", box("stsd", u32(0), u32(1), box("hvc1", ByteArray(78), colr)))))))
    private val ftyp = box("ftyp", "isom".toByteArray(), u32(0))
    private val hdr = VideoColour(primaries = 9, transfer = 16, matrix = 9)

    @Test fun anMp4WithItsIndexAtTheEndIsReadInParts() {
        val film = ftyp + box("mdat", ByteArray(3_000_000)) + moov
        serve("/film.mp4", film)
        assertEquals(hdr, StreamColour.read("$base/film.mp4", 10_000))
        // Only the start and the end were asked for.
        assertEquals(2, asked.size, "$asked")
    }

    @Test fun aServerWithoutByteRangesIsReadFromTheStart() {
        serve("/start.mp4", ftyp + moov + box("mdat", ByteArray(500_000)), ranges = false)
        assertEquals(hdr, StreamColour.read("$base/start.mp4", 10_000))
        serve("/end.mp4", ftyp + box("mdat", ByteArray(8_000_000)) + moov, ranges = false)
        assertEquals(VideoColour.Unknown, StreamColour.read("$base/end.mp4", 10_000))
    }

    @Test fun hlsStatesItsRangeOrItsFirstSegmentDoes() {
        val stated = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1,VIDEO-RANGE=PQ\nhigh.m3u8\n#EXT-X-STREAM-INF:BANDWIDTH=2,VIDEO-RANGE=PQ\nlow.m3u8\n"
        serve("/stated/master.m3u8", stated.toByteArray())
        assertEquals(hdr, StreamColour.read("$base/stated/master.m3u8", 10_000))

        serve("/mixed/master.m3u8", stated.replaceFirst("VIDEO-RANGE=PQ", "VIDEO-RANGE=SDR").toByteArray())
        assertEquals(VideoColour.Unknown, StreamColour.read("$base/mixed/master.m3u8", 10_000))

        serve("/fmp4/master.m3u8", "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\nv/media.m3u8\n".toByteArray())
        serve("/fmp4/v/media.m3u8", "#EXTM3U\n#EXT-X-MAP:URI=\"init.mp4\"\n#EXTINF:4,\ns0.m4s\n".toByteArray(), ranges = false)
        serve("/fmp4/v/init.mp4", ftyp + moov)
        assertEquals(hdr, StreamColour.read("$base/fmp4/master.m3u8", 10_000))
        assertTrue(asked.none { "s0.m4s" in it })

        serve("/ts/media.m3u8", "#EXTM3U\n#EXTINF:4,\ns0.ts\n".toByteArray())
        assertEquals(VideoColour.Unknown, StreamColour.read("$base/ts/media.m3u8", 10_000))
    }

    @Test fun whateverGoesWrongLeavesTheColoursUnknownInTime() {
        server.createContext("/silent") { Thread.sleep(3_000); it.close() }
        val start = System.nanoTime()
        assertEquals(VideoColour.Unknown, StreamColour.read("$base/silent", 300))
        assertTrue((System.nanoTime() - start) / 1_000_000 < 2_000)
        assertEquals(VideoColour.Unknown, StreamColour.read("$base/missing", 2_000))
        assertEquals(VideoColour.Unknown, StreamColour.read("rtsp://127.0.0.1/x", 2_000))
    }
}
