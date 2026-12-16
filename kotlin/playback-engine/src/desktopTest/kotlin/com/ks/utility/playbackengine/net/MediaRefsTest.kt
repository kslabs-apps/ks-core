package com.ks.utility.playbackengine.net

import com.ks.utility.playbackengine.desktop.isWebLink
import com.ks.utility.playbackengine.desktop.mediaRefOfLink
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MediaRefsTest {
    @Test fun onlyHttpAndHttpsAddressesAreWebLinks() {
        assertTrue(isWebLink("http://192.168.1.2:8096/film.mp4"))
        assertTrue(isWebLink("HTTPS://example.org/a/b.m3u8?key=1"))
        listOf("file:///tmp/a.mp4", "/tmp/a.mp4", "C:\\films\\a.mkv", "rtsp://host/x", "http://", "https:// bad", "--flag").forEach {
            assertFalse(isWebLink(it), it)
        }
    }

    @Test fun aLinkIsNamedByItsFileElseItsServer() {
        assertEquals("My film.mp4", mediaRefOfLink("http://host/films/My%20film.mp4?key=secret").title)
        assertEquals("host.lan", mediaRefOfLink("https://host.lan/").title)
    }
}
