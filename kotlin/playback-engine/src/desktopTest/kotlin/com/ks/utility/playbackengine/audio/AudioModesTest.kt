package com.ks.utility.playbackengine.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val RATE = 48_000

/** Every sound mode, measured on test signals: what it promises, at Original's loudness, unclipped. */
class AudioModesTest {
    private val modes = listOf(
        AudioPreset.Cinema, AudioPreset.Dialogue, AudioPreset.Night, AudioPreset.LoudClear,
        AudioPreset.Music, AudioPreset.BassBoost, AudioPreset.Vocal,
    )

    private fun chain(preset: AudioPreset, output: AudioOutput? = null, channels: Int = 2) =
        assertNotNull(AudioSettings(videoPreset = preset).chain(MediaKind.Video)).tunedFor(output, channels)

    /** Programme-like sound: noise with equal energy per octave, differing between channels, as loud as [level]. */
    private fun noise(seconds: Double, channels: Int = 2, level: (Double) -> Double = { 0.08 }): FloatArray {
        val frames = (seconds * RATE).toInt()
        val out = FloatArray(frames * channels)
        val random = Random(7)
        for (c in 0 until channels) {
            val b = DoubleArray(7)
            for (f in 0 until frames) {
                val white = random.nextDouble() * 2 - 1
                // Paul Kellet's pink noise filter.
                b[0] = 0.99886 * b[0] + white * 0.0555179; b[1] = 0.99332 * b[1] + white * 0.0750759
                b[2] = 0.96900 * b[2] + white * 0.1538520; b[3] = 0.86650 * b[3] + white * 0.3104856
                b[4] = 0.55000 * b[4] + white * 0.5329522; b[5] = -0.7616 * b[5] - white * 0.0168980
                val pink = b.sum() + white * 0.5362
                b[6] = white * 0.115926
                out[f * channels + c] = (pink * 0.2 * level(f.toDouble() / RATE)).toFloat()
            }
        }
        return out
    }

    private fun process(chain: AudioChain?, signal: FloatArray, channels: Int = 2): FloatArray {
        val out = signal.copyOf()
        val dsp = AudioDsp(RATE, channels)
        dsp.set(chain)
        val block = FloatArray(1024 * channels)
        var at = 0
        while (at < out.size) {
            val n = minOf(block.size, out.size - at)
            out.copyInto(block, 0, at, at + n)
            dsp.process(block, n / channels)
            block.copyInto(out, at, 0, n)
            at += n
        }
        return out
    }

    /** Integrated loudness in LUFS, from [fromSeconds] on. */
    private fun loudness(signal: FloatArray, channels: Int = 2, fromSeconds: Double = 0.0, toSeconds: Double = 1e9): Double {
        val meter = KPower(RATE, channels)
        var sum = 0.0
        var n = 0
        for (f in 0 until signal.size / channels) {
            val p = meter.frame(signal, f * channels)
            val t = f.toDouble() / RATE
            if (t >= fromSeconds && t < toSeconds) { sum += p; n++ }
        }
        return -0.691 + 10 * log10(sum / n)
    }

    private fun peak(signal: FloatArray) = signal.maxOf { abs(it) }

    @Test fun everyModeOnEveryOutputIsAsLoudAsOriginalAndNeverClips() {
        val signal = noise(20.0)
        val original = loudness(signal, fromSeconds = 2.0)
        val report = mutableListOf<String>()
        for (mode in modes) for (output in listOf(null) + AudioOutput.entries) {
            val chain = chain(mode, output) ?: continue
            val out = process(chain, signal)
            val difference = loudness(out, fromSeconds = 2.0) - original
            if (abs(difference) > 1.0) report += "$mode on $output: ${"%.2f".format(difference)} LU"
            assertTrue(peak(out) <= 0.892f, "$mode on $output clips: ${peak(out)}")
        }
        assertEquals(emptyList(), report)
    }

    @Test fun aFullScaleSignalWithTheStrongestSettingsStaysBelowTheCeiling() {
        val loud = FloatArray(RATE * 2 * 3) { sin(2 * PI * 60 * (it / 2) / RATE).toFloat() }
        val settings = AudioSettings(videoPreset = AudioPreset.BassBoost, bass = CONTROL_MAX, dialogue = CONTROL_MAX)
        assertTrue(peak(process(settings.chain(MediaKind.Video), loud)) <= 0.892f)
    }

    /** The level of a tone at [hz] after the mode, against the level of a 500 Hz tone mixed with it. */
    private fun lift(preset: AudioPreset, hz: Int, against: Int = 500): Double {
        fun tone(f: Int, i: Int) = 0.02 * sin(2 * PI * f * i / RATE)
        val frames = RATE * 6
        val signal = FloatArray(frames * 2) { (tone(hz, it / 2) + tone(against, it / 2)).toFloat() }
        // Tone only: the dynamics are measured on their own.
        val out = process(chain(preset)!!.copy(dynamics = Dynamics.None), signal)
        fun level(x: FloatArray, f: Int): Double {
            var re = 0.0; var im = 0.0
            for (i in RATE * 3 until frames) {
                re += x[i * 2] * kotlin.math.cos(2 * PI * f * i / RATE); im += x[i * 2] * sin(2 * PI * f * i / RATE)
            }
            return 20 * log10(sqrt(re * re + im * im))
        }
        return (level(out, hz) - level(signal, hz)) - (level(out, against) - level(signal, against))
    }

    @Test fun clearDialogueRaisesSpeechAndTheCentre() {
        for (hz in listOf(1000, 2000, 4000)) assertTrue(lift(AudioPreset.Dialogue, hz) >= if (hz == 1000) 1.0 else 2.0, "$hz Hz: ${lift(AudioPreset.Dialogue, hz)}")
        // 5.1: the same sound in every channel comes out louder in the centre.
        val one = noise(6.0, 1)
        val six = FloatArray(one.size * 6) { one[it / 6] }
        val out = process(chain(AudioPreset.Dialogue, channels = 6), six, 6)
        fun rms(c: Int) = sqrt((0 until out.size / 6).sumOf { out[it * 6 + c].toDouble().pow(2) })
        val centre = 20 * log10(rms(2) / rms(0))
        assertTrue(centre >= 4.0, "centre against left: $centre dB")
    }

    @Test fun bassBoostRaisesTheBass() {
        for (hz in listOf(40, 62, 100)) assertTrue(lift(AudioPreset.BassBoost, hz) >= 3.0, "$hz Hz: ${lift(AudioPreset.BassBoost, hz)}")
    }

    @Test fun vocalsRaiseThePresenceBand() {
        for (hz in listOf(1000, 2000, 3000)) assertTrue(lift(AudioPreset.Vocal, hz, against = 150) >= 3.0, "$hz Hz: ${lift(AudioPreset.Vocal, hz, against = 150)}")
    }

    @Test fun nightModeNarrowsTheLoudnessRangeByAtLeastSixLu() {
        // Quiet speech and explosions in turn, 30 dB apart.
        val signal = noise(40.0) { t -> if ((t / 5).toInt() % 2 == 0) 0.01 else 0.32 }
        val out = process(chain(AudioPreset.Night), signal)
        fun range(x: FloatArray): Double {
            // The middle of each stretch, after the first round.
            val levels = (2 until 8).map { loudness(x, fromSeconds = it * 5 + 1.0, toSeconds = it * 5 + 5.0) }
            return levels.max() - levels.min()
        }
        val narrowed = range(signal) - range(out)
        assertTrue(narrowed >= 6.0, "narrowed by $narrowed LU (${range(signal)} to ${range(out)})")
        assertTrue(peak(out) <= 0.892f)
    }

    @Test fun comparingGivesTheOriginalAtOnceWithoutAStep() {
        val tone = FloatArray(RATE * 2) { (0.2 * sin(2 * PI * 100 * (it / 2) / RATE)).toFloat() }
        val dsp = AudioDsp(RATE, 2)
        dsp.set(chain(AudioPreset.BassBoost))
        val first = tone.copyOf().also { dsp.process(it, RATE) }
        dsp.compareOriginal(true)
        val held = tone.copyOf().also { dsp.process(it, RATE) }
        // Sample for sample the input, once the 15 ms fade is over.
        for (i in RATE / 20 * 2 until held.size) assertEquals(tone[i], held[i], "sample $i")
        var step = 0f
        var last = first[first.size - 2]
        for (i in held.indices step 2) { step = max(step, abs(held[i] - last)); last = held[i] }
        assertTrue(step < 0.05f, "a step of $step is a click")
        dsp.compareOriginal(false)
        val back = tone.copyOf().also { dsp.process(it, RATE) }
        assertTrue(abs(back[back.size - 4] - tone[tone.size - 4]) > 0.001f || abs(back[back.size / 2] - tone[tone.size / 2]) > 0.001f)
    }

    @Test fun noEffectsLeaveTheSamplesAsTheyAre() {
        val signal = noise(1.0)
        assertTrue(process(null, signal).contentEquals(signal))
    }

    @Test fun surroundGoesToHdmiUntouchedUnlessTheModeNeedsProcessing() {
        assertNull(chain(AudioPreset.Music, AudioOutput.Hdmi, channels = 6))
        assertNull(chain(AudioPreset.BassBoost, AudioOutput.Hdmi, channels = 8))
        assertNotNull(chain(AudioPreset.Night, AudioOutput.Hdmi, channels = 6))
        assertNotNull(chain(AudioPreset.Music, AudioOutput.Hdmi, channels = 2))
        assertEquals(AudioPreset.Cinema, automaticPreset(MediaKind.Video))
        assertEquals(AudioPreset.Music, automaticPreset(MediaKind.Music))
    }

    /** libVLC has no limiter: a mode there is quieter than Original by these amounts, never louder. */
    @Test fun onTheDesktopEveryModeIsQuieterByAKnownAmount() {
        for (mode in modes) {
            val change = chain(mode)!!.loudnessChangeDb
            assertTrue(change in -7f..0f, "$mode: $change dB")
        }
    }

    @Test fun eachOutputHasItsOwnTuning() {
        val tunings = AudioOutput.entries.map { chain(AudioPreset.Cinema, it)!! }
        assertEquals(tunings.size, tunings.toSet().size)
    }

    @Test fun softKneeTransitionsSmoothlyAroundThreshold() {
        val night = Dynamics.Night
        assertEquals(6f, night.kneeDb)
        assertEquals(5f, night.ratio)
        assertEquals(2f, night.attackMs)
        assertEquals(280f, night.releaseMs)
        assertEquals(13f, night.makeupDb)

        val slope = 1f - 1f / night.ratio
        val halfKnee = night.kneeDb * 0.5f
        // Below the knee: zero gain reduction.
        assertEquals(0f, compressorReductionDb(night.thresholdDb - halfKnee - 5f, night))
        assertEquals(0f, compressorReductionDb(night.thresholdDb - halfKnee, night))
        // Exactly at the threshold (knee midpoint): quadratic formula gives slope * knee / 8.
        val atThreshold = compressorReductionDb(night.thresholdDb, night)
        assertEquals(slope * night.kneeDb / 8f, atThreshold, 1e-4f)
        // Above the knee: joins the linear curve continuously.
        val atTop = compressorReductionDb(night.thresholdDb + halfKnee, night)
        assertEquals(halfKnee * slope, atTop, 1e-4f)
        assertEquals((halfKnee + 10f) * slope, compressorReductionDb(night.thresholdDb + halfKnee + 10f, night), 1e-4f)

        // Monotonic and smooth across the entire knee transition (no jumps).
        var prev = 0f
        var stepDb = night.thresholdDb - halfKnee - 1f
        while (stepDb <= night.thresholdDb + halfKnee + 1f) {
            val cur = compressorReductionDb(stepDb, night)
            assertTrue(cur >= prev - 1e-5f, "reduction dropped at $stepDb dB: $prev -> $cur")
            assertTrue(cur - prev < 0.25f, "discontinuity at $stepDb dB: $prev -> $cur")
            prev = cur
            stepDb += 0.25f
        }

        // Backward-compatible hard knee (kneeDb == 0f) for Light/Loud.
        assertEquals(0f, Dynamics.Light.kneeDb)
        assertEquals(0f, compressorReductionDb(Dynamics.Light.thresholdDb, Dynamics.Light))
        assertTrue(compressorReductionDb(Dynamics.Light.thresholdDb + 1f, Dynamics.Light) > 0f)
    }

    @Test fun nightModeTamesFullScaleTransientBurstWhileLiftingQuietSpeech() {
        val nightChain = chain(AudioPreset.Night)!!
        assertEquals(10, nightChain.bandsDb.size)
        assertEquals(listOf(-8f, -6f, -3.5f, -1f), nightChain.bandsDb.take(4))
        assertEquals(5f, nightChain.centerDb)

        // 2 s quiet speech (~-38 dBFS) -> 0.5 s 0 dBFS transient burst -> 2 s quiet speech.
        val frames = RATE * 5
        val burstStart = RATE * 2
        val burstEnd = burstStart + RATE / 2
        val signal = FloatArray(frames * 2) { idx ->
            val f = idx / 2
            val amp = if (f in burstStart until burstEnd) 1.0 else 0.012
            (amp * sin(2 * PI * 1500 * f / RATE)).toFloat()
        }
        val out = process(nightChain, signal)
        // Burst must never clip above the -1 dBFS limiter ceiling.
        val burstPeak = (burstStart * 2 until burstEnd * 2).maxOf { abs(out[it]) }
        assertTrue(burstPeak <= 0.892f, "0 dBFS burst clipped: $burstPeak")

        // Quiet speech after settling must stay clearly lifted relative to the burst.
        val speechRms = sqrt((RATE until burstStart).sumOf { out[it * 2].toDouble().pow(2) } / (burstStart - RATE))
        val burstRms = sqrt((burstStart + RATE / 8 until burstEnd).sumOf { out[it * 2].toDouble().pow(2) } / (burstEnd - burstStart - RATE / 8))
        val inRatioDb = 20 * log10(1.0 / 0.012)
        val outRatioDb = 20 * log10(burstRms / speechRms)
        assertTrue(inRatioDb - outRatioDb >= 10.0, "expected >=10 dB crest narrowing, got ${inRatioDb - outRatioDb} dB ($inRatioDb -> $outRatioDb)")
    }

    @Test fun clearDialogueAndMusicPresetsPreserveExpectedCurves() {
        val dialogue = chain(AudioPreset.Dialogue)!!
        assertEquals(10, dialogue.bandsDb.size)
        assertTrue(dialogue.bandsDb[0] < 0f && dialogue.bandsDb[6] > 3f)
        assertEquals(Dynamics.Light, dialogue.dynamics)
        assertEquals(6f, dialogue.centerDb)

        val music = chain(AudioPreset.Music)!!
        assertEquals(10, music.bandsDb.size)
        assertTrue(music.bandsDb[1] > 0f && music.bandsDb[8] > 0f)
        assertEquals(Dynamics.None, music.dynamics)
        assertEquals(0f, music.centerDb)
        assertTrue(music.width > 1f)
    }

    @Test fun passthroughPolicyDecodesForProcessingModesUnlessUserOptsOut() {
        for (preset in listOf(AudioPreset.Night, AudioPreset.Dialogue, AudioPreset.LoudClear, AudioPreset.Cinema)) {
            val c = chain(preset)!!
            assertTrue(shouldDecodeForEffects(preferEffects = true, chain = c), "$preset should decode PCM when effects preferred")
            assertEquals(false, shouldDecodeForEffects(preferEffects = false, chain = c), "$preset must allow passthrough when user opts out")
        }
        // Tone-only modes without dynamics or centre lift do not force PCM bypass of HDMI passthrough.
        for (preset in listOf(AudioPreset.Music, AudioPreset.BassBoost)) {
            assertEquals(false, shouldDecodeForEffects(preferEffects = true, chain = chain(preset)))
        }
        assertEquals(false, shouldDecodeForEffects(preferEffects = true, chain = null))
    }
}
