package com.ks.utility.voice.android

import com.ks.utility.voice.SpokenNumberNormalizer
import com.ks.utility.voice.VadConfig
import com.ks.utility.voice.VoiceDomainAdapter
import com.ks.utility.voice.VoiceNormalizer

/**
 * Heart Engine voice pipeline wiring Android capture directly into `com.ks:utility-voice`
 * (Spec 94 §5):
 * - Runs the shared 20 ms RMS VAD pause cutter when raw PCM samples are supplied.
 * - Always zeroizes raw PCM buffers in RAM (`finally`) even if processing fails.
 * - Applies script-safe EN/HI/Hinglish filtering plus the host app's [VoiceDomainAdapter].
 * - Extracts exact integer-paise amounts and relative date hints via [SpokenNumberNormalizer].
 */
public class VoiceCapturePipeline(
    private val adapter: VoiceDomainAdapter = DefaultVoiceDomainAdapter,
    private val vadConfig: VadConfig = VadConfig(),
    private val maxPromptChars: Int = DEFAULT_MAX_PROMPT_CHARS,
) {
    /** Domain vocabulary hints forwarded to the offline recognizer. */
    public fun vocabularyHints(): List<String> = adapter.vocabularyHints

    /**
     * Processes a recognized transcript (and optional mono 16-bit PCM buffer).
     * If [pcmSamples] is non-null, its contents are ALWAYS zeroized before this method returns.
     */
    public fun process(
        rawTranscript: String,
        pcmSamples: ShortArray? = null,
    ): ProcessedVoiceUtterance {
        val segments = try {
            if (pcmSamples != null && pcmSamples.isNotEmpty()) {
                VoiceNormalizer.cutSpeechSegments(pcmSamples, vadConfig)
            } else {
                emptyList()
            }
        } finally {
            if (pcmSamples != null) {
                VoiceNormalizer.zeroizePcm(pcmSamples)
            }
        }
        val scriptSafe = VoiceNormalizer.filterScriptSafePrompt(rawTranscript, maxChars = maxPromptChars)
        val postProcessed = VoiceNormalizer.filterScriptSafePrompt(
            adapter.postProcess(scriptSafe),
            maxChars = maxPromptChars,
        )
        return ProcessedVoiceUtterance(
            cleanedTranscript = postProcessed,
            amount = SpokenNumberNormalizer.parseAmount(postProcessed),
            dateHint = SpokenNumberNormalizer.parseRelativeDateHint(postProcessed),
            speechSegments = segments,
        )
    }

    /** Zeroizes a byte PCM buffer in place via `com.ks:utility-voice`. */
    public fun zeroizePcm(buf: ByteArray) {
        VoiceNormalizer.zeroizePcm(buf)
    }

    /** Zeroizes a short PCM buffer in place via `com.ks:utility-voice`. */
    public fun zeroizePcm(buf: ShortArray) {
        VoiceNormalizer.zeroizePcm(buf)
    }

    /** Zeroizes a float PCM buffer in place via `com.ks:utility-voice`. */
    public fun zeroizePcm(buf: FloatArray) {
        VoiceNormalizer.zeroizePcm(buf)
    }

    public companion object {
        public const val DEFAULT_MAX_PROMPT_CHARS: Int = 1024
    }
}

private object DefaultVoiceDomainAdapter : VoiceDomainAdapter
