package com.ks.utility.voice.android

import com.ks.utility.voice.RelativeDateHint
import com.ks.utility.voice.SpeechSegment
import com.ks.utility.voice.SpokenAmount

/** Reason why on-device voice dictation could not start or complete. */
public enum class UnavailableReason {
    /** Device runs below Android 13 (API 33), where `createOnDeviceSpeechRecognizer` is unavailable. */
    OS_TOO_OLD,

    /** Device/OEM does not have an on-device speech recognition pack installed for offline use. */
    PACK_UNAVAILABLE,

    /** User declined the on-demand `RECORD_AUDIO` permission request. */
    PERMISSION_DENIED,

    /** User declined `RECORD_AUDIO` permanently ("Don't ask again"); manual input stays usable. */
    PERMISSION_PERMANENTLY_DENIED,

    /** Audio input or recognizer reported an error (busy, audio fault, or cancelled). */
    MIC_BUSY_OR_ERROR,

    /** Listening completed without detecting usable speech. */
    NO_SPEECH_DETECTED,

    /** Optional user-imported TinyASR offline pack has not been installed via SAF. */
    TINY_ASR_NOT_INSTALLED,
}

/**
 * Host seam implementing the `android-ask-permission-on-demand` pattern:
 * - [isMicrophoneAllowed] MUST have zero side effects and MUST NOT trigger any dialog.
 * - [requestMicrophonePermission] is invoked strictly after an explicit user tap on the mic button.
 */
public interface VoicePermissionHost {
    public fun isMicrophoneAllowed(): Boolean

    public fun shouldShowMicrophoneRationale(): Boolean

    public fun requestMicrophonePermission(onResult: (granted: Boolean) -> Unit)
}

/** Normalized on-device voice state driving host UI while keeping manual entry always usable. */
public sealed interface VoiceUiState {
    public val manualInputAvailable: Boolean get() = true

    /** Idle with microphone permission already granted. */
    public data object Ready : VoiceUiState

    /** Idle before permission is granted; no dialog shown yet, explain-and-tap button is shown. */
    public data object NeedsPermissionPrompt : VoiceUiState

    /** Actively listening through the on-device recognizer or local TinyASR engine. */
    public data class Listening(public val localeTag: String) : VoiceUiState

    /** Completed utterance processed through [com.ks.utility.voice.VoiceDomainAdapter] and normalizers. */
    public data class Recognized(public val utterance: ProcessedVoiceUtterance) : VoiceUiState

    /** Permission declined or on-device speech unavailable; manual fallback remains unlocked. */
    public data class Unavailable(public val reason: UnavailableReason) : VoiceUiState
}

/** Result returned by an [OnDeviceVoiceEngine] attempt. */
public sealed interface VoiceResult {
    public data class Success(public val utterance: ProcessedVoiceUtterance) : VoiceResult
    public data class Unavailable(public val reason: UnavailableReason) : VoiceResult
}

/** Structured output after passing a raw transcript / optional PCM buffer through `com.ks:utility-voice`. */
public data class ProcessedVoiceUtterance(
    public val cleanedTranscript: String,
    public val amount: SpokenAmount?,
    public val dateHint: RelativeDateHint?,
    public val speechSegments: List<SpeechSegment>,
)

/** Abstraction over the underlying offline recognizer so unit tests run purely on the JVM. */
public interface VoiceRecognizerBackend {
    public fun availabilityReason(): UnavailableReason?

    public fun startListening(
        localeTag: String,
        vocabularyHints: List<String>,
        onResult: (rawTranscript: String?) -> Unit,
        onError: (reason: UnavailableReason) -> Unit,
    )

    public fun stopListening()

    public fun release()
}

/** Public contract for KS-Suite offline Android voice dictation engines (Spec 94 §§4–5). */
public interface OnDeviceVoiceEngine {
    public fun checkAvailability(): UnavailableReason?

    public fun startListening(
        localeTag: String = DEFAULT_LOCALE_TAG,
        onResult: (VoiceResult) -> Unit,
    )

    public fun stopListening()

    public fun release()

    public companion object {
        public const val DEFAULT_LOCALE_TAG: String = "en-IN"
        public const val HINDI_LOCALE_TAG: String = "hi-IN"
    }
}
