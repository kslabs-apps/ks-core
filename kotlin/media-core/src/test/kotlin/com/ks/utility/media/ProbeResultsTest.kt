package com.ks.utility.media

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The shared conformance results (specs/plan-media-engine.md, phase 1: "one fixture set, two
 * implementations"): `MediaProbe`'s whole answer for every fixture of the committed corpus,
 * written as `src/test/resources/probe-results/<file>.json` (schema `ks-media-probe/1`). This test
 * fails when media-core's answer differs from the committed file; the Rust `media` feature's test
 * `rust/tests/media_probe.rs` compares its own answer with the same files, so the two probes
 * cannot drift apart unnoticed. After a deliberate change, regenerate with
 * `KS_UPDATE_PROBE_RESULTS=1 ./gradlew test` and commit the files with the change.
 */
class ProbeResultsTest {
    private val fixtures = File(checkNotNull(javaClass.getResource("/fixtures/manifest.json")).toURI()).parentFile
    private val results = File("src/test/resources/probe-results")

    @Test
    fun theProbeGivesTheCommittedResults() {
        val update = System.getenv("KS_UPDATE_PROBE_RESULTS") == "1"
        val media = fixtures.listFiles { f -> !f.name.endsWith(".json") && !f.name.startsWith(".") }!!.sortedBy { it.name }
        assertTrue(media.size >= 20, "the committed corpus is present")
        if (update) results.mkdirs()
        val stale = mutableListOf<String>()
        for (file in media) {
            val json = render(file.name, MediaProbe.probe(file))
            val committed = File(results, "${file.name}.json")
            if (update) {
                committed.writeText(json)
            } else if (!committed.isFile || committed.readText().replace("\r\n", "\n") != json) { // a Windows checkout may add CRs
                stale += file.name
            }
        }
        if (stale.isNotEmpty()) {
            fail("probe results differ from src/test/resources/probe-results (regenerate with KS_UPDATE_PROBE_RESULTS=1 if the change is meant): $stale")
        }
    }

    companion object {
        /** `ks-media-probe/1`: one object per file, keys in a fixed order, one line per track. */
        fun render(name: String, result: ProbeResult): String {
            val out = StringBuilder()
            out.append("{\"schema\":\"ks-media-probe/1\",\"file\":").append(str(name))
            when (result) {
                is ProbeResult.Failure -> {
                    out.append(",\"ok\":false,\"reason\":").append(str(result.error.reason.name))
                    out.append(",\"container\":").append(str(result.error.container.name)).append("}\n")
                }
                is ProbeResult.Success -> {
                    val i = result.info
                    out.append(",\"ok\":true,\"container\":").append(str(i.container.name))
                    out.append(",\"brand\":").append(str(i.brand))
                    out.append(",\"durationUs\":").append(i.durationUs)
                    out.append(",\"sizeBytes\":").append(i.sizeBytes)
                    out.append(",\"title\":").append(str(i.title))
                    out.append(",\"writingApp\":").append(str(i.writingApp))
                    out.append(",\"layoutIssues\":[").append(i.layoutIssues.map { it.name }.sorted().joinToString(",") { str(it) }).append("]")
                    out.append(",\"tracks\":[")
                    i.tracks.forEachIndexed { n, t ->
                        if (n > 0) out.append(",")
                        out.append("\n  ").append(track(t))
                    }
                    out.append("\n]}\n")
                }
            }
            return out.toString()
        }

        private fun track(t: TrackInfo): String = buildString {
            append("{\"id\":").append(t.id)
            append(",\"type\":").append(str(t.type.name))
            append(",\"codec\":").append(str(t.codec.name))
            append(",\"codecTag\":").append(str(t.codecTag))
            append(",\"language\":").append(str(t.language))
            append(",\"name\":").append(str(t.name))
            append(",\"default\":").append(t.isDefault)
            append(",\"forced\":").append(t.isForced)
            append(",\"durationUs\":").append(t.durationUs)
            append(",\"sizeBytes\":").append(t.sizeBytes)
            append(",\"bitRate\":").append(t.bitRate)
            append(",\"sampleCount\":").append(t.sampleCount)
            append(",\"encrypted\":").append(t.encrypted)
            append(",\"video\":")
            val v = t.video
            if (v == null) {
                append("null")
            } else {
                append("{\"width\":").append(v.width).append(",\"height\":").append(v.height)
                append(",\"displayWidth\":").append(v.displayWidth).append(",\"displayHeight\":").append(v.displayHeight)
                // Frame rates are compared with a relative tolerance: Kotlin and Rust print doubles differently.
                append(",\"frameRate\":").append(v.frameRate?.let { "%.9f".format(java.util.Locale.ROOT, it) })
                append(",\"bitDepth\":").append(v.bitDepth)
                append(",\"hdr\":").append(str(v.hdr.name))
                append(",\"colour\":")
                val c = v.colour
                if (c == null) {
                    append("null")
                } else {
                    append("{\"primaries\":").append(c.primaries).append(",\"transfer\":").append(c.transfer)
                    append(",\"matrix\":").append(c.matrix).append(",\"fullRange\":").append(c.fullRange)
                    append(",\"masteringDisplay\":").append(c.masteringDisplay)
                    append(",\"maxCll\":").append(c.maxCll).append(",\"maxFall\":").append(c.maxFall).append("}")
                }
                append(",\"dolbyVision\":")
                val d = v.dolbyVision
                if (d == null) {
                    append("null")
                } else {
                    append("{\"profile\":").append(d.profile).append(",\"level\":").append(d.level)
                    append(",\"rpu\":").append(d.rpuPresent).append(",\"el\":").append(d.enhancementLayerPresent)
                    append(",\"bl\":").append(d.baseLayerPresent).append(",\"compatibility\":").append(d.baseLayerCompatibility).append("}")
                }
                append("}")
            }
            append(",\"audio\":")
            val a = t.audio
            if (a == null) {
                append("null")
            } else {
                append("{\"sampleRate\":").append(a.sampleRate).append(",\"channels\":").append(a.channels)
                append(",\"bitDepth\":").append(a.bitDepth).append("}")
            }
            append("}")
        }

        private fun str(s: String?): String {
            if (s == null) return "null"
            val b = StringBuilder("\"")
            for (ch in s) {
                when {
                    ch == '"' -> b.append("\\\"")
                    ch == '\\' -> b.append("\\\\")
                    ch < ' ' || ch.code in 0x7F..0x9F -> b.append("\\u%04x".format(ch.code))
                    else -> b.append(ch)
                }
            }
            return b.append('"').toString()
        }
    }
}
