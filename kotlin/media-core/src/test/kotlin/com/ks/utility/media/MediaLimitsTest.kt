package com.ks.utility.media

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

/**
 * The limits that bound the probe on untrusted files (specs/plan-media-engine.md, section 6):
 * nesting depth, sample counts and total bytes held, checked before anything is allocated, and the
 * probe's boundary turning a stack or heap exhaustion into LIMIT_EXCEEDED instead of a crash.
 * The Rust twin is `limits_are_enforced` in `rust/tests/media_probe.rs`.
 */
class MediaLimitsTest {
    private fun fixture(name: String) = File(checkNotNull(javaClass.getResource("/fixtures/$name")).toURI())

    private fun reason(name: String, limits: MediaLimits): MediaError.Reason? =
        (MediaProbe.probe(fixture(name), limits) as? ProbeResult.Failure)?.error?.reason

    private val files = listOf("mp4-h264-aac-faststart.mp4", "mp4-fragmented.mp4", "mkv-h264-aac-multitrack.mkv", "webm-vp9-opus.webm")

    @Test
    fun theDefaultsReadEveryFixture() {
        // issue: KU-063
        for (name in files) assertIs<ProbeResult.Success>(MediaProbe.probe(fixture(name)), name)
    }

    @Test
    fun nestingDeeperThanTheLimitIsRefused() {
        // issue: KU-063
        // MP4: moov 1, trak 2, mdia 3, its children 4, stbl 5. Matroska: Segment's child 2,
        // TrackEntry 3, its children 4, Video's children 5.
        for (name in files) assertEquals(MediaError.Reason.LIMIT_EXCEEDED, reason(name, MediaLimits(maxNestingDepth = 4)), name)
        for (name in files) assertIs<ProbeResult.Success>(MediaProbe.probe(fixture(name), MediaLimits(maxNestingDepth = 12)), name)
    }

    @Test
    fun aTrackDeclaringMoreSamplesThanTheLimitIsRefused() {
        // issue: KU-063
        // The H.264 fixtures hold 12 video samples; the fragmented one declares them in its trun boxes.
        for (name in listOf("mp4-h264-aac-faststart.mp4", "mp4-fragmented.mp4")) {
            assertEquals(MediaError.Reason.LIMIT_EXCEEDED, reason(name, MediaLimits(maxSampleCount = 5)), name)
        }
    }

    @Test
    fun structuresOverTheTotalAllocationAreRefusedBeforeReading() {
        // issue: KU-063
        for (name in files) assertEquals(MediaError.Reason.LIMIT_EXCEEDED, reason(name, MediaLimits(maxTotalAllocationBytes = 64)), name)
    }

    @Test
    fun stackAndHeapExhaustionAreLimitResultsNotCrashes() {
        // issue: KU-063
        for (error in listOf(StackOverflowError(), OutOfMemoryError())) {
            val source = object : ByteSource {
                override val size = 1_000L
                override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int = throw error
                override fun close() {}
            }
            val result = MediaProbe.probe(source)
            assertIs<ProbeResult.Failure>(result)
            assertEquals(MediaError.Reason.LIMIT_EXCEEDED, result.error.reason)
        }
    }

    @Test
    fun theNewLimitsMustBePositive() {
        // issue: KU-063
        assertFailsWith<IllegalArgumentException> { MediaLimits(maxNestingDepth = 0) }
        assertFailsWith<IllegalArgumentException> { MediaLimits(maxSampleCount = 0) }
        assertFailsWith<IllegalArgumentException> { MediaLimits(maxTotalAllocationBytes = 0) }
    }
}
