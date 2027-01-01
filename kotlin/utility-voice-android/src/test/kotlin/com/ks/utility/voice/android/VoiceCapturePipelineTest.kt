package com.ks.utility.voice.android

import com.ks.utility.voice.Currency
import com.ks.utility.voice.VoiceDomainAdapter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class VoiceCapturePipelineTest {
    private class ExpenseTestAdapter : VoiceDomainAdapter {
        override val vocabularyHints: List<String> = listOf("HDFC Card", "Rahul", "Priya")
        override fun postProcess(transcript: String): String =
            transcript.replace("hdfc", "HDFC", ignoreCase = true)
    }

    @Test
    fun runsVadCutterAndZeroizesPcmBufferInRam() {
        val sampleRate = 16_000
        // 100 ms silence + 200 ms speech + 300 ms silence
        val pcm = ShortArray(sampleRate * 600 / 1000)
        for (i in (sampleRate * 100 / 1000) until (sampleRate * 300 / 1000)) {
            pcm[i] = 4000
        }
        val pipeline = VoiceCapturePipeline(adapter = ExpenseTestAdapter())

        val utterance = pipeline.process("  Dinner ₹1,200 hdfc\u202E card today  ", pcmSamples = pcm)

        assertEquals(1, utterance.speechSegments.size)
        assertTrue(pcm.all { it == 0.toShort() }, "PCM buffer must be zeroized in place after processing")
        assertEquals("Dinner ₹1,200 HDFC card today", utterance.cleanedTranscript)
        assertEquals(120_000L, utterance.amount?.paise)
        assertEquals(Currency.INR, utterance.amount?.currency)
        assertEquals(0, utterance.dateHint?.dayOffset)
    }

    @Test
    fun parsesHindiAndHinglishAmountsAndDateHints() {
        val pipeline = VoiceCapturePipeline()

        val chai = pipeline.process("चाय 40 नकद")
        assertEquals(4_000L, chai.amount?.paise)

        val dedhSau = pipeline.process("डेढ़ सौ रुपये कल")
        assertEquals(15_000L, dedhSau.amount?.paise)
        assertEquals(Currency.INR, dedhSau.amount?.currency)
        assertEquals(-1, dedhSau.dateHint?.dayOffset)
        assertEquals(true, dedhSau.dateHint?.ambiguous)
    }

    @Test
    fun coordinatorForwardsHintsAndRejectsBlankOrControlOnlyTranscripts() {
        val backend = FakeVoiceBackend(nextTranscript = "\u202E\u200B   ")
        val engine = CoordinatorOnDeviceVoiceEngine(backend, VoiceCapturePipeline(ExpenseTestAdapter()))

        var received: VoiceResult? = null
        engine.startListening { received = it }

        assertEquals(listOf("HDFC Card", "Rahul", "Priya"), backend.lastHints)
        assertEquals(VoiceResult.Unavailable(UnavailableReason.NO_SPEECH_DETECTED), received)
    }

    @Test
    fun coordinatorReturnsProcessedSuccessForValidTranscript() {
        val backend = FakeVoiceBackend(nextTranscript = "Coffee $4.50 yesterday")
        val engine = CoordinatorOnDeviceVoiceEngine(backend, VoiceCapturePipeline())

        var received: VoiceResult? = null
        engine.startListening { received = it }

        val ok = assertIs<VoiceResult.Success>(received)
        assertEquals(450L, ok.utterance.amount?.paise)
        assertEquals(Currency.USD, ok.utterance.amount?.currency)
        assertEquals(-1, ok.utterance.dateHint?.dayOffset)
        assertEquals(false, ok.utterance.dateHint?.ambiguous)
    }
}
