---
type: Specification
title: Audio effects
description: The playback engine's audio presets, bass and dialogue controls and custom equalizer, as KS JaiPlayer shows them, how each platform applies them, their limits, and how they are tested.
tags: [audio, equalizer, dialogue, plugin, android, google-tv, macos, windows]
---

# Audio effects

The sound modes of the shared player screen (its Sound panel; the suite's shared player screen plan, U2c and U2d). An engine takes the resolved chains (`setAudioEffects(video, music)`); the choices are kept by each app. KS JaiPlayer's own panel, a built-in plugin, uses the same engine settings until it moves to the shared screen.

## The modes

| Group | Mode (`AudioPreset`) | Tone (equalizer) | Android and Google TV also |
|---|---|---|---|
| Movies and shows | Cinema | bass and the 2 kHz presence band | light compression, centre +3 dB, wider stereo |
| | Clear dialogue (`Dialogue`) | bass down, 1 to 4 kHz up | light compression, centre +6 dB |
| | Night mode | deep bass down, speech up | strong compression (quiet speech up, loud effects down), centre +4 dB |
| | Loud and clear | gentle lift | compression with make-up gain |
| Music | Music | warm bass, clear highs | slightly wider stereo |
| | Bass boost | +4 to +6 dB below 125 Hz | |
| | Vocals (`Vocal`) | 500 Hz to 4 kHz up, bass down | centre +3 dB |
| | Original | none: the audio is not processed | |

**Auto** (`automaticPreset`) is Cinema for videos and Music for songs. **Bass** and **Dialogue**, 0 to 10, add to any mode but Original. The ten-band custom equalizer stays in the engine.

**On macOS and Windows** the shared screen offers only what an equalizer does well: Clear dialogue (its equalizer form), Music, Bass boost, Vocals, Original, the Bass and Dialogue levels and the custom equalizer. Cinema, Night mode and Loud and clear are shown on Android and Google TV only. **Auto there plays videos as Original**, since Cinema is not offered, and songs as Music.

## Equal loudness, no clipping

- **Android and Google TV:** after the equalizer and dynamics the result is brought to the loudness of the input (K-weighted as in ITU-R BS.1770, over about 30 s, starting from the loudness expected of the mode), then the limiter holds peaks at -1 dBFS. Measured on a test signal, every mode on every output is within 1 LU of Original.
- Because of this, **Loud and clear is not louder than Original** over time: it is denser, with quiet parts raised. A mode for quiet speakers that is meant to be louder conflicts with equal loudness; the by-ear test decides whether it stays.
- **macOS and Windows: equal loudness is not met.** libVLC's equalizer has no limiter, so each mode's highest boost is taken off before it (nothing clips), which leaves the mode quieter than Original: about Bass boost 6.7, Vocals 3.4, Clear dialogue 3.3, Music 3.2, Cinema 2.9, Night 2.6, Loud and clear 1.1 dB (calculated from the curves). While comparing, Original is lowered by the same amount, so the comparison is fair. Meeting the target there needs the app's own audio processing in place of libVLC's.

## Compare

`PlayerEngine.compareOriginal(held)` plays the sound without the mode while held. Android fades between the two over 15 ms with no gap; libVLC changes its equalizer while playing.

## Tuning per output

Android reads where media sound goes (`PlaybackState.audioOutput`: TV speakers, phone speaker, headphones, Bluetooth, HDMI) and follows changes; before Android 13 it takes the connected outputs in Android's usual order. `AudioChain.tunedFor`: a phone speaker gets nothing in the deepest bands and the bass moved up; TV speakers less deep bass and more presence; headphones and Bluetooth half the widening; HDMI three quarters of the tone. Surround sound to HDMI passes untouched unless the mode changes dynamics or the centre (Music and Bass boost pass it through). The desktop engine does not know its output and tunes nothing.

## Per platform

**Android and Google TV** (`EffectsAudioProcessor` running `AudioDsp`, in Media3's audio sink before its speed change): the equalizer (peaking filters on libVLC's bands), centre-channel gain, stereo width, a compressor, loudness matching and a peak limiter at -1 dBFS with instant attack and no look-ahead, so it adds no latency and never clips. 16-bit and float PCM; other formats pass unchanged. Original or effects off copies the samples bit for bit.

**Dolby and DTS passthrough** (a TV or receiver that decodes the sound itself): encoded audio never reaches the processor, so effects cannot apply. The panel says so and how to turn passthrough off (the device's sound settings). JaiPlayer never turns passthrough off by itself.

**macOS and Windows** (`VlcPlayerEngine.applyEffects`): libVLC 3's own equalizer, already in the bundled LGPL plugins, changed live with `libvlc_media_player_set_equalizer`. Its preamp is the headroom: 12 dB means unchanged level (0 dB would lower everything by 12 dB, measured). Original turns the equalizer off, so the audio passes unchanged. Limits, which the panel states: no compressor, limiter, centre-channel gain or stereo width. libVLC 3 replaces its list of audio filters with the equalizer alone and offers no public way to add its `compressor` filter at run time, so Night mode and Loud and clear change the tone only on desktop.

No preset claims Dolby Atmos, DTS:X or any other licensed technology.

## Dependencies, cost and performance

No new library, service or permission on any platform: Media3's audio processor interface and libVLC's equalizer were already there; the DSP is about 150 lines of Kotlin. Cost per sample on Android: up to ten second-order filters per channel plus one envelope follower; Original skips all of it. Release sizes and start-up are compared with v1.11.3 in the DEV build report ([Progress](https://github.com/kslabs-apps/jaiplayer/blob/dev/specs/progress.md)).

## Tests

Automated (`./gradlew desktopTest` in `kotlin/playback-engine`):
- `AudioModesTest`, on generated signals, through the same processing Android uses: every mode on every output within 1 LU of Original and never above -1 dBFS; the strongest settings on a full-scale tone stay below the ceiling; Clear dialogue raises 1 to 4 kHz and the centre channel; Bass boost raises below 125 Hz; Vocals raises 1 to 3 kHz; Night mode narrows the loudness range by at least 6 LU; comparing returns the input sample for sample after the fade, without a click; surround to HDMI passes untouched unless needed; each output differs; the desktop's quieter modes stay within known bounds.
- `VlcEqualizerIntegrationTest` (bundled libVLC, sound captured, nothing heard): libVLC's bands are `BAND_HZ`; the preamp keeps the level; a change applies while playing.

None of this says a mode sounds better. That is the owner's test.

## By ear (the owner, before a release)

On the TV, the Pixel and the Mac, with a film with dialogue, an action scene, a song with strong bass and a vocal song. For each mode, hold compare (OK on TV, the mode on the phone, Option on the Mac) and answer: can I hear it, and is it better for its purpose? A mode with no audible improvement is removed.

| Mode | Listen for |
|---|---|
| Cinema | fuller sound, wider stage, voices still clear |
| Clear dialogue | voices easier to follow over music and effects |
| Night mode | whispers audible, explosions not startling, no pumping |
| Loud and clear | quiet speakers easier to hear, no distortion |
| Music | warmer bass, crisper highs, not harsh |
| Bass boost | deeper bass without buzzing or crackle |
| Vocals | the singer forward, instruments behind |

Also: headphones, Bluetooth and HDMI or a soundbar; 5.1 files; seeking, playback speed and lip sync unchanged; with a receiver, the passthrough note.
