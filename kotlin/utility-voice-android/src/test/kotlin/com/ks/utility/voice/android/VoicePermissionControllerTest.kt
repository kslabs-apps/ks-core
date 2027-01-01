package com.ks.utility.voice.android

import com.ks.utility.voice.Currency
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class FakePermissionHost(
    var allowed: Boolean = false,
    var showRationale: Boolean = true,
    var nextGrantResult: Boolean = false,
) : VoicePermissionHost {
    var questionsAsked: Int = 0
    override fun isMicrophoneAllowed(): Boolean = allowed
    override fun shouldShowMicrophoneRationale(): Boolean = showRationale
    override fun requestMicrophonePermission(onResult: (granted: Boolean) -> Unit) {
        questionsAsked++
        allowed = nextGrantResult
        onResult(nextGrantResult)
    }
}

internal class FakeVoiceBackend(
    var unavailable: UnavailableReason? = null,
    var nextTranscript: String? = null,
    var nextError: UnavailableReason? = null,
) : VoiceRecognizerBackend {
    var listenStarts: Int = 0
    var stops: Int = 0
    var releases: Int = 0
    var lastLocale: String? = null
    var lastHints: List<String> = emptyList()

    override fun availabilityReason(): UnavailableReason? = unavailable

    override fun startListening(
        localeTag: String,
        vocabularyHints: List<String>,
        onResult: (rawTranscript: String?) -> Unit,
        onError: (reason: UnavailableReason) -> Unit,
    ) {
        listenStarts++
        lastLocale = localeTag
        lastHints = vocabularyHints
        val err = nextError
        if (err != null) {
            onError(err)
        } else {
            onResult(nextTranscript)
        }
    }

    override fun stopListening() {
        stops++
    }

    override fun release() {
        releases++
    }
}

class VoicePermissionControllerTest {
    @Test
    fun firstScreenCheckNeverPromptsOrStartsListening() {
        val host = FakePermissionHost(allowed = false)
        val backend = FakeVoiceBackend()
        val controller = VoicePermissionController(host, CoordinatorOnDeviceVoiceEngine(backend))

        val state = controller.onScreenShown()

        assertEquals(VoiceUiState.NeedsPermissionPrompt, state)
        assertTrue(state.manualInputAvailable)
        assertEquals(0, host.questionsAsked)
        assertEquals(0, backend.listenStarts)
    }

    @Test
    fun tappingMicAsksOnceAndDenialKeepsManualInputUsable() {
        val host = FakePermissionHost(allowed = false, showRationale = true, nextGrantResult = false)
        val backend = FakeVoiceBackend()
        val controller = VoicePermissionController(host, CoordinatorOnDeviceVoiceEngine(backend))

        controller.onScreenShown()
        val afterTap = controller.onMicButtonTapped()

        assertEquals(1, host.questionsAsked)
        assertEquals(0, backend.listenStarts)
        assertEquals(VoiceUiState.Unavailable(UnavailableReason.PERMISSION_DENIED), afterTap)
        assertTrue(afterTap.manualInputAvailable)
    }

    @Test
    fun permanentDenialReportsDistinctReasonAndKeepsManualInput() {
        val host = FakePermissionHost(allowed = false, showRationale = false, nextGrantResult = false)
        val backend = FakeVoiceBackend()
        val controller = VoicePermissionController(host, CoordinatorOnDeviceVoiceEngine(backend))

        controller.onScreenShown()
        val afterTap = controller.onMicButtonTapped()

        assertEquals(1, host.questionsAsked)
        assertEquals(VoiceUiState.Unavailable(UnavailableReason.PERMISSION_PERMANENTLY_DENIED), afterTap)
        assertTrue(afterTap.manualInputAvailable)
    }

    @Test
    fun grantingOnTapStartsListeningAndReturnsNormalizedUtterance() {
        val host = FakePermissionHost(allowed = false, nextGrantResult = true)
        val backend = FakeVoiceBackend(nextTranscript = "चाय 40 रुपये")
        val controller = VoicePermissionController(host, CoordinatorOnDeviceVoiceEngine(backend))

        controller.onScreenShown()
        val result = controller.onMicButtonTapped(OnDeviceVoiceEngine.HINDI_LOCALE_TAG)

        assertEquals(1, host.questionsAsked)
        assertEquals(1, backend.listenStarts)
        assertEquals(OnDeviceVoiceEngine.HINDI_LOCALE_TAG, backend.lastLocale)
        val recognized = assertIs<VoiceUiState.Recognized>(result)
        assertEquals("चाय 40 रुपये", recognized.utterance.cleanedTranscript)
        assertEquals(4000L, recognized.utterance.amount?.paise)
        assertEquals(Currency.INR, recognized.utterance.amount?.currency)
    }

    @Test
    fun unavailableEngineNeverPromptsForMicrophonePermission() {
        val host = FakePermissionHost(allowed = false)
        val backend = FakeVoiceBackend(unavailable = UnavailableReason.PACK_UNAVAILABLE)
        val controller = VoicePermissionController(host, CoordinatorOnDeviceVoiceEngine(backend))

        val shown = controller.onScreenShown()
        val tapped = controller.onMicButtonTapped()

        assertEquals(VoiceUiState.Unavailable(UnavailableReason.PACK_UNAVAILABLE), shown)
        assertEquals(VoiceUiState.Unavailable(UnavailableReason.PACK_UNAVAILABLE), tapped)
        assertEquals(0, host.questionsAsked)
        assertEquals(0, backend.listenStarts)
        assertTrue(tapped.manualInputAvailable)
    }

    @Test
    fun oldAndroidVersionReportsOsTooOldWithoutPrompting() {
        val host = FakePermissionHost(allowed = false)
        val backend = FakeVoiceBackend(unavailable = UnavailableReason.OS_TOO_OLD)
        val controller = VoicePermissionController(host, CoordinatorOnDeviceVoiceEngine(backend))

        assertEquals(VoiceUiState.Unavailable(UnavailableReason.OS_TOO_OLD), controller.onScreenShown())
        assertEquals(0, host.questionsAsked)
    }

    @Test
    fun stopAndReleaseDelegateAndKeepStateConsistent() {
        val host = FakePermissionHost(allowed = true)
        val backend = FakeVoiceBackend(nextTranscript = "Tea 20")
        val controller = VoicePermissionController(host, CoordinatorOnDeviceVoiceEngine(backend))

        assertEquals(VoiceUiState.Ready, controller.onScreenShown())
        assertEquals(VoiceUiState.Ready, controller.onStopTapped())
        assertEquals(1, backend.stops)
        controller.release()
        assertEquals(1, backend.releases)
        assertNull(backend.lastErrorOrNull())
    }

    private fun FakeVoiceBackend.lastErrorOrNull(): UnavailableReason? = nextError
}
