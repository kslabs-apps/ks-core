package com.ks.utility.playbackengine.audio

import kotlin.concurrent.Volatile
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * The audio effects for decoded PCM (Android and Google TV; libVLC has its own equalizer):
 * the 10-band equalizer, centre-channel gain, stereo width, a compressor and a peak limiter, in
 * that order, on interleaved float samples (-1 to 1). No look-ahead, so it adds no latency.
 * Before the limiter the result is brought to the loudness of the input (K-weighted, over about
 * half a minute), so a mode never seems better only by being louder.
 *
 * [set] may be called from any thread; the audio thread picks up the new settings at the next
 * buffer. With null the samples pass through unchanged.
 */
class AudioDsp(private val sampleRate: Int, private val channels: Int) {
    private class Plan(
        val coefficients: Array<DoubleArray>,
        val active: IntArray,
        val preamp: Float,
        val center: Float,
        val width: Float,
        val dynamics: Dynamics,
        val attack: Float,
        val release: Float,
        val makeup: Float,
        /** The gain expected to give the input's loudness, before anything has been measured. */
        val expectedMatch: Float,
    )

    @Volatile private var plan: Plan? = null
    @Volatile private var original = false

    /** The plan being heard, kept while it fades out; how much of it is heard, 0 to 1. */
    private var heard: Plan? = null
    private var wet = 0f
    private var running = false
    private val fadeStep = 1f / (FADE_MS * 0.001f * sampleRate)

    // Loudness matching: the K-weighted energy going in and coming out, older sound counting less.
    private val before = KPower(sampleRate, channels)
    private val after = KPower(sampleRate, channels)
    private var energyIn = 0.0
    private var energyOut = 0.0
    private var matched: Plan? = null
    private var match = 1f
    private val matchKeep = exp(-1.0 / (MATCH_SECONDS * sampleRate))
    private val dry = FloatArray(channels)

    // Filter state per band and channel (transposed direct form II).
    private val z1 = Array(BAND_HZ.size) { DoubleArray(channels) }
    private val z2 = Array(BAND_HZ.size) { DoubleArray(channels) }
    private var envelope = 0f
    private var limiterGain = 1f
    private val limiterRelease = coefficient(LIMITER_RELEASE_MS)

    /** The centre channel in Android's order for 5.1 and 7.1 (FL, FR, FC, LFE, …); -1 otherwise. */
    private val centerIndex = if (channels >= 6) 2 else -1

    fun set(chain: AudioChain?) {
        plan = chain?.let { c ->
            val coefficients = Array(BAND_HZ.size) { peakingCoefficients(BAND_HZ[it], c.bandsDb[it], sampleRate) }
            // Headroom for the boosts: the limiter catches what is left, so half of the peak is enough.
            Plan(
                coefficients = coefficients,
                active = coefficients.indices.filter { coefficients[it][1] != 0.0 || coefficients[it][0] != 1.0 }.toIntArray(),
                preamp = dbToGain(-c.peakBoostDb * 0.5f),
                center = if (centerIndex >= 0) dbToGain(c.centerDb) else 1f,
                width = if (channels == 2) c.width else 1f,
                dynamics = c.dynamics,
                attack = coefficient(c.dynamics.attackMs),
                release = coefficient(c.dynamics.releaseMs),
                makeup = dbToGain(c.dynamics.makeupDb),
                expectedMatch = dbToGain(
                    -(equalizerLoudnessDb(c.bandsDb, sampleRate) - c.peakBoostDb * 0.5f + typicalDynamicsDb(c.dynamics)),
                ),
            )
        }
    }

    /** With [held] the sound is heard as it is, for comparing; the change fades over a few milliseconds. */
    fun compareOriginal(held: Boolean) {
        original = held
    }

    /** What [dynamics] does to sound at a usual level (-20 dBFS peaks). */
    private fun typicalDynamicsDb(dynamics: Dynamics): Float {
        if (dynamics == Dynamics.None) return 0f
        return dynamics.makeupDb - compressorReductionDb(-20f, dynamics)
    }

    /** Forgets the filters' and the detectors' state, after a seek. */
    fun reset() {
        z1.forEach { it.fill(0.0) }
        z2.forEach { it.fill(0.0) }
        envelope = 0f
        limiterGain = 1f
        before.reset()
        after.reset()
    }

    /** Processes [frames] frames of interleaved [samples] in place. */
    fun process(samples: FloatArray, frames: Int) {
        val target = plan
        // A mode chosen before the first sound is heard from the start; one chosen later fades in.
        if (!running && target != null && !original) wet = 1f
        running = true
        if (target != null) heard = target
        val p = heard ?: return
        if (matched !== p) {
            // A new mode starts from the loudness expected of it, worth half a second of listening.
            matched = p
            val start = sampleRate * 0.5 * TYPICAL_POWER
            energyIn = start
            energyOut = start / (p.expectedMatch.toDouble() * p.expectedMatch)
            match = p.expectedMatch
        }
        val ch = channels
        val active = p.active
        val on = if (target == null || original) 0f else 1f
        for (f in 0 until frames) {
            val base = f * ch
            for (c in 0 until ch) dry[c] = samples[base + c]
            val powerIn = before.frame(samples, base)
            var peak = 0f
            for (c in 0 until ch) {
                var x = samples[base + c].toDouble()
                for (k in active) {
                    val co = p.coefficients[k]
                    val y = co[0] * x + z1[k][c]
                    z1[k][c] = co[1] * x - co[3] * y + z2[k][c]
                    z2[k][c] = co[2] * x - co[4] * y
                    x = y
                }
                var v = x.toFloat() * p.preamp
                if (c == centerIndex) v *= p.center
                samples[base + c] = v
            }
            if (p.width != 1f) {
                val l = samples[base]; val r = samples[base + 1]
                val mid = (l + r) * 0.5f; val side = (l - r) * 0.5f * p.width
                samples[base] = mid + side; samples[base + 1] = mid - side
            }
            for (c in 0 until ch) peak = max(peak, abs(samples[base + c]))

            var gain = 1f
            if (p.dynamics != Dynamics.None) {
                envelope = if (peak > envelope) p.attack * envelope + (1 - p.attack) * peak
                else p.release * envelope + (1 - p.release) * peak
                val levelDb = 20f * log10(envelope + 1e-9f)
                val reductionDb = compressorReductionDb(levelDb, p.dynamics)
                gain = dbToGain(-reductionDb) * p.makeup
            }
            if (gain != 1f) for (c in 0 until ch) samples[base + c] *= gain
            val powerOut = after.frame(samples, base)
            // Silence says nothing about loudness.
            if (powerIn > SILENT_POWER) {
                energyIn = energyIn * matchKeep + powerIn
                energyOut = energyOut * matchKeep + powerOut
            }
            if (f % MATCH_EVERY == 0) match = sqrt(energyIn / max(energyOut, 1e-12)).toFloat().coerceIn(MIN_MATCH, MAX_MATCH)
            peak = 0f
            for (c in 0 until ch) {
                samples[base + c] *= match
                peak = max(peak, abs(samples[base + c]))
            }
            // Peak limiter at -1 dBFS: instant attack, so nothing ever clips; smooth release.
            val limit = if (peak > CEILING) CEILING / peak else 1f
            limiterGain = if (limit < limiterGain) limit else limit + (limiterGain - limit) * limiterRelease
            // Between the mode and the sound as it is, without a step.
            wet = if (wet < on) minOf(on, wet + fadeStep) else maxOf(on, wet - fadeStep)
            for (c in 0 until ch) {
                val processed = samples[base + c] * limiterGain
                samples[base + c] = if (wet >= 1f) processed else dry[c] + (processed - dry[c]) * wet
            }
        }
        // Faded out altogether: nothing more to do until a mode is chosen.
        if (target == null && wet <= 0f) heard = null
    }

    private fun coefficient(ms: Float): Float = exp(-1f / (ms * 0.001f * sampleRate))

    private companion object {
        const val CEILING = 0.891f // -1 dBFS
        const val LIMITER_RELEASE_MS = 80f
        const val FADE_MS = 15f
        const val MATCH_SECONDS = 30.0
        const val MATCH_EVERY = 64
        const val MIN_MATCH = 0.25f
        const val MAX_MATCH = 4f
        /** The power of ordinary programme sound, about -23 LUFS, and of silence, -60. */
        const val TYPICAL_POWER = 0.006
        const val SILENT_POWER = 1e-6
        fun dbToGain(db: Float): Float = 10f.pow(db / 20f)
    }
}

/**
 * Gain reduction in dB for an envelope at [levelDb] under [dynamics], using a quadratic soft knee
 * of width [Dynamics.kneeDb] centered on [Dynamics.thresholdDb] (zero extra latency, zero alloc).
 */
internal fun compressorReductionDb(levelDb: Float, dynamics: Dynamics): Float {
    if (dynamics == Dynamics.None || dynamics.ratio <= 1f) return 0f
    val slope = 1f - 1f / dynamics.ratio
    val over = levelDb - dynamics.thresholdDb
    val knee = dynamics.kneeDb
    if (knee > 0f) {
        val halfKnee = knee * 0.5f
        return when {
            over <= -halfKnee -> 0f
            over >= halfKnee -> over * slope
            else -> {
                val d = over + halfKnee
                slope * d * d / (2f * knee)
            }
        }
    }
    return if (over > 0f) over * slope else 0f
}

/** Clamps for writing back to 16-bit PCM (the limiter already keeps samples within -1 dBFS). */
internal fun Float.toPcm16(): Short = (min(1f, max(-1f, this)) * 32767f).toInt().toShort()
