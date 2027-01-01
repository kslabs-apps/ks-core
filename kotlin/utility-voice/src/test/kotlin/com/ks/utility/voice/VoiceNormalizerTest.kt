package com.ks.utility.voice

import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class VoiceNormalizerTest {
    private fun findVectorsFile(): File {
        val dir = generateSequence(File(".").absoluteFile) { it.parentFile }
            .first { File(it, "shared/voice-test-vectors.tsv").isFile }
        return File(dir, "shared/voice-test-vectors.tsv")
    }

    @Test fun sharedVoiceVectorsMatch() {
        val file = findVectorsFile()
        var checked = 0
        file.readLines(Charsets.UTF_8).forEachIndexed { idx, line ->
            val trimmed = line.trimEnd('\r')
            if (trimmed.isEmpty() || trimmed.startsWith('#')) return@forEachIndexed
            val cols = trimmed.split('\t')
            assertEquals(3, cols.size, "line ${idx + 1}: expected 3 TSV columns: $trimmed")
            val (kind, input, expected) = cols
            checked++
            when (kind) {
                "digits" -> assertEquals(
                    expected,
                    VoiceNormalizer.normalizeDigits(input),
                    "line ${idx + 1} digits($input)",
                )
                "amount" -> {
                    val got = VoiceNormalizer.parseSpokenAmount(input)?.let {
                        "${it.paise}:${it.currency?.code ?: "NONE"}"
                    } ?: "NONE"
                    assertEquals(expected, got, "line ${idx + 1} amount($input)")
                }
                "date" -> {
                    val got = VoiceNormalizer.parseRelativeDateHint(input)?.let {
                        "${it.dayOffset}:${it.ambiguous}"
                    } ?: "NONE"
                    assertEquals(expected, got, "line ${idx + 1} date($input)")
                }
                "learnt" -> {
                    val got = VoiceNormalizer.normalizeLearntWord(input) ?: "DROP"
                    assertEquals(expected, got, "line ${idx + 1} learnt($input)")
                }
                "prompt" -> assertEquals(
                    expected,
                    VoiceNormalizer.filterScriptSafePrompt(input, maxChars = 128),
                    "line ${idx + 1} prompt($input)",
                )
                else -> error("line ${idx + 1}: unknown vector kind $kind")
            }
        }
        assertTrue(checked >= 70, "expected >= 70 shared vectors, got $checked")
    }

    @Test fun zeroizeClearsAllPcmBuffers() {
        val s = shortArrayOf(1, Short.MIN_VALUE, Short.MAX_VALUE, 42)
        VoiceNormalizer.zeroizePcm(s)
        assertContentEquals(shortArrayOf(0, 0, 0, 0), s)

        val b = byteArrayOf(1, -1, 127, 7)
        VoiceNormalizer.zeroizePcm(b)
        assertContentEquals(byteArrayOf(0, 0, 0, 0), b)

        val f = floatArrayOf(0.5f, -1.0f, 0.25f)
        VoiceNormalizer.zeroizePcm(f)
        assertContentEquals(floatArrayOf(0f, 0f, 0f), f)
    }

    @Test fun learntWordsDeduplicatesCapsAndRedacts() {
        val input = listOf(
            "  Chai! ",
            "chai",
            "sk-1234567890",
            "किराना",
            "user@example.com",
            "4111-2222-3333-4444",
            "ऑटो",
        )
        assertEquals(listOf("chai", "किराना"), VoiceNormalizer.normalizeLearntWords(input, maxWords = 2))
        assertEquals(listOf("chai", "किराना", "ऑटो"), VoiceNormalizer.normalizeLearntWords(input, maxWords = 10))
    }

    @Test fun vadCutsTwoSegmentsAcrossSilence() {
        val cfg = VadConfig(
            sampleRateHz = 16_000,
            frameMs = 20,
            rmsThreshold = 500.0,
            minSilenceMs = 100,
            minSpeechMs = 60,
        )
        val pcm = ShortArray(1600 + 3200 + 3200 + 1600 + 3200)
        for (i in 1600 until 4800) pcm[i] = 1200
        for (i in 8000 until 9600) pcm[i] = 900

        val segs = VoiceNormalizer.cutSpeechSegments(pcm, cfg)
        assertEquals(2, segs.size)
        assertEquals(1600, segs[0].startSample)
        assertEquals(4800, segs[0].endSample)
        assertEquals(8000, segs[1].startSample)
        assertEquals(9600, segs[1].endSample)
    }

    @Test fun domainAdapterDefaultPostProcessesPrompt() {
        val adapter = object : VoiceDomainAdapter {
            override val vocabularyHints = listOf("chai", "किराना")
        }
        assertEquals(listOf("chai", "किराना"), adapter.vocabularyHints)
        assertEquals("चाय ₹40 आज", adapter.postProcess("  चाय\u202E  ₹40\t\nआज  "))
        assertEquals(15_000L, SpokenNumberNormalizer.parseAmountPaise("डेढ़ सौ"))
    }
}
