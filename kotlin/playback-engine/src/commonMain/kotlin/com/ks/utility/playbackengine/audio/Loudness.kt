package com.ks.utility.playbackengine.audio

import kotlin.math.PI
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.cos
import kotlin.math.sqrt
import kotlin.math.tan

/*
 * Loudness as people hear it (ITU-R BS.1770): the K-weighting filter, which the sound modes use
 * so that none seems better only by being louder (specs/playback-audio-effects.md).
 */

/** The two K-weighting filters at [sampleRate], each as (b0, b1, b2, a1, a2). */
internal fun kWeightingCoefficients(sampleRate: Int): List<DoubleArray> {
    // A shelf of +4 dB above about 1.7 kHz (the head), then a high pass at 38 Hz.
    val shelfK = tan(PI * 1681.974450955533 / sampleRate)
    val shelfQ = 0.7071752369554196
    val vh = 10.0.pow(3.999843853973347 / 20)
    val vb = vh.pow(0.4996667741545416)
    val a0 = 1 + shelfK / shelfQ + shelfK * shelfK
    val shelf = doubleArrayOf(
        (vh + vb * shelfK / shelfQ + shelfK * shelfK) / a0, 2 * (shelfK * shelfK - vh) / a0,
        (vh - vb * shelfK / shelfQ + shelfK * shelfK) / a0, 2 * (shelfK * shelfK - 1) / a0,
        (1 - shelfK / shelfQ + shelfK * shelfK) / a0,
    )
    val passK = tan(PI * 38.13547087602444 / sampleRate)
    val passQ = 0.5003270373238773
    val p0 = 1 + passK / passQ + passK * passK
    val pass = doubleArrayOf(1.0, -2.0, 1.0, 2 * (passK * passK - 1) / p0, (1 - passK / passQ + passK * passK) / p0)
    return listOf(shelf, pass)
}

private fun gain(c: DoubleArray, w: Double): Double {
    val cw = cos(w); val sw = sin(w); val c2 = cos(2 * w); val s2 = sin(2 * w)
    val nr = c[0] + c[1] * cw + c[2] * c2; val ni = -(c[1] * sw + c[2] * s2)
    val dr = 1 + c[3] * cw + c[4] * c2; val di = -(c[3] * sw + c[4] * s2)
    return sqrt((nr * nr + ni * ni) / (dr * dr + di * di))
}

/**
 * How much louder, in dB, the equalizer curve [bandsDb] makes ordinary programme sound: its gain
 * weighted by hearing over a spectrum with equal energy in every octave.
 */
internal fun equalizerLoudnessDb(bandsDb: List<Float>, sampleRate: Int = 48000): Float {
    val filters = BAND_HZ.indices.map { peakingCoefficients(BAND_HZ[it], bandsDb[it], sampleRate) }
    val weighting = kWeightingCoefficients(sampleRate)
    var flat = 0.0
    var shaped = 0.0
    for (step in 0..120) {
        // Equal steps of pitch from 40 Hz to 16 kHz.
        val hz = 40.0 * 400.0.pow(step / 120.0)
        val w = 2 * PI * hz / sampleRate
        val heard = weighting.fold(1.0) { all, c -> all * gain(c, w) }.pow(2)
        flat += heard
        shaped += heard * filters.fold(1.0) { all, c -> all * gain(c, w) }.pow(2)
    }
    return (10 * log10(shaped / flat)).toFloat()
}

/** The K-weighted power of a stream of frames: one filter state per channel. */
internal class KPower(sampleRate: Int, private val channels: Int) {
    private val c = kWeightingCoefficients(sampleRate)
    private val z = Array(2 * 2) { DoubleArray(channels) }

    /** BS.1770: the surrounds count more, the low-frequency channel not at all. */
    private val weight = DoubleArray(channels) { i -> if (channels >= 6 && i == 3) 0.0 else if (channels >= 6 && i >= 4) 1.41 else 1.0 }

    fun frame(samples: FloatArray, base: Int): Double {
        var power = 0.0
        for (ch in 0 until channels) {
            var x = samples[base + ch].toDouble()
            for (f in 0..1) {
                val k = c[f]
                val y = k[0] * x + z[2 * f][ch]
                z[2 * f][ch] = k[1] * x - k[3] * y + z[2 * f + 1][ch]
                z[2 * f + 1][ch] = k[2] * x - k[4] * y
                x = y
            }
            power += weight[ch] * x * x
        }
        return power
    }

    fun reset() = z.forEach { it.fill(0.0) }
}
