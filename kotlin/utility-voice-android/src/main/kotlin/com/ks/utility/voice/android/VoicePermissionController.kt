package com.ks.utility.voice.android

/**
 * On-demand permission & voice state machine following the `android-ask-permission-on-demand` skill:
 * 1. [onScreenShown] checks [VoicePermissionHost.isMicrophoneAllowed] without any side effect and
 *    never prompts the user automatically.
 * 2. [onMicButtonTapped] asks for `RECORD_AUDIO` only on explicit user intent, and only if the
 *    on-device recognizer is actually available (so we never ask a pointless permission on older or
 *    unsupported devices).
 * 3. Every refusal or unavailability state keeps `manualInputAvailable == true`.
 */
public class VoicePermissionController(
    private val permissionHost: VoicePermissionHost,
    private val engine: OnDeviceVoiceEngine,
) {
    private var currentState: VoiceUiState = VoiceUiState.NeedsPermissionPrompt
    private var askedBefore: Boolean = false

    public val state: VoiceUiState
        get() = currentState

    /**
     * Call when the screen opens. Performs a zero-side-effect check only:
     * never triggers a system permission dialog and never starts listening automatically.
     */
    public fun onScreenShown(): VoiceUiState {
        val unavailable = engine.checkAvailability()
        if (unavailable != null) {
            currentState = VoiceUiState.Unavailable(unavailable)
            return currentState
        }
        currentState = if (permissionHost.isMicrophoneAllowed()) {
            VoiceUiState.Ready
        } else {
            VoiceUiState.NeedsPermissionPrompt
        }
        return currentState
    }

    /** Call strictly from an explicit user tap on the microphone button. */
    public fun onMicButtonTapped(
        localeTag: String = OnDeviceVoiceEngine.DEFAULT_LOCALE_TAG,
    ): VoiceUiState {
        val unavailable = engine.checkAvailability()
        if (unavailable != null) {
            currentState = VoiceUiState.Unavailable(unavailable)
            return currentState
        }
        if (permissionHost.isMicrophoneAllowed()) {
            beginListening(localeTag)
            return currentState
        }

        askedBefore = true
        permissionHost.requestMicrophonePermission { granted ->
            if (granted) {
                beginListening(localeTag)
            } else {
                val permanentlyDenied = askedBefore && !permissionHost.shouldShowMicrophoneRationale()
                currentState = VoiceUiState.Unavailable(
                    if (permanentlyDenied) {
                        UnavailableReason.PERMISSION_PERMANENTLY_DENIED
                    } else {
                        UnavailableReason.PERMISSION_DENIED
                    },
                )
            }
        }
        return currentState
    }

    /** Stops an active capture cleanly and returns to [VoiceUiState.Ready] or [VoiceUiState.NeedsPermissionPrompt]. */
    public fun onStopTapped(): VoiceUiState {
        engine.stopListening()
        return onScreenShown()
    }

    /** Resets transient recognition/error states back to idle without prompting. */
    public fun dismissStatus(): VoiceUiState = onScreenShown()

    public fun release() {
        engine.release()
    }

    private fun beginListening(localeTag: String) {
        currentState = VoiceUiState.Listening(localeTag)
        engine.startListening(localeTag) { result ->
            currentState = when (result) {
                is VoiceResult.Success -> VoiceUiState.Recognized(result.utterance)
                is VoiceResult.Unavailable -> VoiceUiState.Unavailable(result.reason)
            }
        }
    }
}
