package com.ks.utility.voice.android

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import com.ks.utility.voice.VoiceDomainAdapter

/**
 * Pure-JVM testable coordinator wrapping any [VoiceRecognizerBackend] and [VoiceCapturePipeline].
 * Never logs transcripts or audio. Never falls back to a cloud recognizer.
 */
public class CoordinatorOnDeviceVoiceEngine(
    private val backend: VoiceRecognizerBackend,
    private val pipeline: VoiceCapturePipeline = VoiceCapturePipeline(),
) : OnDeviceVoiceEngine {
    override fun checkAvailability(): UnavailableReason? = backend.availabilityReason()

    override fun startListening(
        localeTag: String,
        onResult: (VoiceResult) -> Unit,
    ) {
        val unavailable = backend.availabilityReason()
        if (unavailable != null) {
            onResult(VoiceResult.Unavailable(unavailable))
            return
        }
        backend.startListening(
            localeTag = localeTag,
            vocabularyHints = pipeline.vocabularyHints(),
            onResult = { raw ->
                val text = raw?.trim().orEmpty()
                if (text.isEmpty()) {
                    onResult(VoiceResult.Unavailable(UnavailableReason.NO_SPEECH_DETECTED))
                } else {
                    val utterance = pipeline.process(text)
                    if (utterance.cleanedTranscript.isEmpty()) {
                        onResult(VoiceResult.Unavailable(UnavailableReason.NO_SPEECH_DETECTED))
                    } else {
                        onResult(VoiceResult.Success(utterance))
                    }
                }
            },
            onError = { reason ->
                onResult(VoiceResult.Unavailable(reason))
            },
        )
    }

    override fun stopListening() {
        backend.stopListening()
    }

    override fun release() {
        backend.release()
    }
}

/**
 * Android 13+ on-device `SpeechRecognizer` engine (zero cloud fallback, zero network calls).
 * On API < 33 or OEM devices without an on-device speech pack, cleanly reports [UnavailableReason]
 * so the host app keeps manual entry active or offers an optional SAF-imported TinyASR pack.
 */
public class AndroidOnDeviceVoiceEngine(
    context: Context,
    adapter: VoiceDomainAdapter? = null,
    private val pipeline: VoiceCapturePipeline = if (adapter != null) {
        VoiceCapturePipeline(adapter = adapter)
    } else {
        VoiceCapturePipeline()
    },
    sdkInt: Int = Build.VERSION.SDK_INT,
) : OnDeviceVoiceEngine {
    private val appContext: Context = context.applicationContext
    private val delegate: CoordinatorOnDeviceVoiceEngine = CoordinatorOnDeviceVoiceEngine(
        backend = AndroidSpeechRecognizerBackend(appContext, sdkInt),
        pipeline = pipeline,
    )

    override fun checkAvailability(): UnavailableReason? = delegate.checkAvailability()

    override fun startListening(
        localeTag: String,
        onResult: (VoiceResult) -> Unit,
    ) {
        delegate.startListening(localeTag, onResult)
    }

    override fun stopListening() {
        delegate.stopListening()
    }

    override fun release() {
        delegate.release()
    }
}

private class AndroidSpeechRecognizerBackend(
    private val context: Context,
    private val sdkInt: Int,
) : VoiceRecognizerBackend {
    private var recognizer: SpeechRecognizer? = null

    override fun availabilityReason(): UnavailableReason? {
        if (sdkInt < Build.VERSION_CODES.TIRAMISU) {
            return UnavailableReason.OS_TOO_OLD
        }
        return if (isOnDeviceAvailableApi33(context)) {
            null
        } else {
            UnavailableReason.PACK_UNAVAILABLE
        }
    }

    override fun startListening(
        localeTag: String,
        vocabularyHints: List<String>,
        onResult: (rawTranscript: String?) -> Unit,
        onError: (reason: UnavailableReason) -> Unit,
    ) {
        val unavailable = availabilityReason()
        if (unavailable != null) {
            onError(unavailable)
            return
        }
        release()
        val sr = createOnDeviceRecognizerApi33(context)
        if (sr == null) {
            onError(UnavailableReason.PACK_UNAVAILABLE)
            return
        }
        recognizer = sr
        var finished = false
        fun finishError(reason: UnavailableReason) {
            if (!finished) {
                finished = true
                onError(reason)
            }
        }
        fun finishResult(text: String?) {
            if (!finished) {
                finished = true
                onResult(text)
            }
        }
        sr.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) = Unit
            override fun onBeginningOfSpeech() = Unit
            override fun onRmsChanged(rmsdB: Float) = Unit
            override fun onBufferReceived(buffer: ByteArray?) {
                // Zeroize any callback PCM audio buffer immediately to avoid retaining voice bytes.
                buffer?.fill(0)
            }

            override fun onEndOfSpeech() = Unit
            override fun onError(error: Int) {
                val reason = when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH,
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT,
                    -> UnavailableReason.NO_SPEECH_DETECTED
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> UnavailableReason.PERMISSION_DENIED
                    SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
                    SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE,
                    -> UnavailableReason.PACK_UNAVAILABLE
                    else -> UnavailableReason.MIC_BUSY_OR_ERROR
                }
                finishError(reason)
            }

            override fun onResults(results: Bundle?) {
                val best = results
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                finishResult(best)
            }

            override fun onPartialResults(partialResults: Bundle?) = Unit
            override fun onEvent(eventType: Int, params: Bundle?) = Unit
        })

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, localeTag)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            if (vocabularyHints.isNotEmpty()) {
                putStringArrayListExtra(RecognizerIntent.EXTRA_BIASING_STRINGS, ArrayList(vocabularyHints))
            }
        }
        try {
            sr.startListening(intent)
        } catch (_: SecurityException) {
            finishError(UnavailableReason.PERMISSION_DENIED)
        } catch (_: RuntimeException) {
            finishError(UnavailableReason.MIC_BUSY_OR_ERROR)
        }
    }

    override fun stopListening() {
        runCatching { recognizer?.stopListening() }
    }

    override fun release() {
        runCatching { recognizer?.destroy() }
        recognizer = null
    }

    private fun isOnDeviceAvailableApi33(ctx: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            SpeechRecognizer.isOnDeviceRecognitionAvailable(ctx)
        } else {
            false
        }

    private fun createOnDeviceRecognizerApi33(ctx: Context): SpeechRecognizer? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching { SpeechRecognizer.createOnDeviceSpeechRecognizer(ctx) }.getOrNull()
        } else {
            null
        }
}
