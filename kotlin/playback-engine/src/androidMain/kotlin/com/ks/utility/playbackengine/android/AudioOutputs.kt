package com.ks.utility.playbackengine.android

import android.app.UiModeManager
import android.content.Context
import android.content.res.Configuration
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import com.ks.utility.playbackengine.audio.AudioOutput

/**
 * Where media sound comes out now. From Android 13 the system says where it routes media; before
 * that the connected outputs are taken in the order Android prefers them: Bluetooth, headphones,
 * HDMI, the speaker.
 */
internal fun currentAudioOutput(context: Context): AudioOutput? {
    val audio = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return null
    val routed = if (Build.VERSION.SDK_INT >= 33) {
        val media = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build()
        runCatching { audio.getAudioDevicesForAttributes(media).map { it.type } }.getOrDefault(emptyList())
    } else {
        emptyList()
    }
    val types = routed.ifEmpty { audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { it.type } }
    val television = (context.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager)
        ?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION
    return audioOutputOf(types, television)
}

/** [types] are `AudioDeviceInfo` types. */
internal fun audioOutputOf(types: List<Int>, television: Boolean): AudioOutput? {
    fun any(vararg wanted: Int) = types.any { it in wanted }
    return when {
        // The newer Bluetooth LE types by number (API 31 and later): headset 26, speaker 27, broadcast 30.
        any(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, 23, 26, 27, 30) -> AudioOutput.Bluetooth
        any(AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_USB_HEADSET) -> AudioOutput.Headphones
        // HDMI, HDMI ARC and eARC (29), and the optical or coaxial line to a receiver.
        any(AudioDeviceInfo.TYPE_HDMI, AudioDeviceInfo.TYPE_HDMI_ARC, 29, AudioDeviceInfo.TYPE_LINE_DIGITAL) -> AudioOutput.Hdmi
        any(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) -> if (television) AudioOutput.TvSpeakers else AudioOutput.PhoneSpeaker
        else -> null
    }
}
