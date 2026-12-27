package com.ks.utility.playbackengine.vlc

import kotlin.test.Test
import kotlin.test.assertTrue

class VlcArgsTest {
    @Test fun defaultAndStatsArgsDisableOsdTitleAndSnapshotPreview() {
        for (withStats in listOf(false, true)) {
            val args = VlcPlayerEngine.vlcArgs(withStats).toSet()
            assertTrue("--no-osd" in args, "missing --no-osd in $args")
            assertTrue("--no-snapshot-preview" in args, "missing --no-snapshot-preview in $args")
            assertTrue("--no-video-title-show" in args, "missing --no-video-title-show in $args")
        }
    }
}
