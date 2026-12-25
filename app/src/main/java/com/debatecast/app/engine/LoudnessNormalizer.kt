package com.debatecast.app.engine

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sign
import kotlin.math.tan
import kotlin.math.tanh

data class LoudnessResult(
    val measuredBeforeLufs: Double,
    val measuredAfterLufs: Double,
    val appliedGainDb: Double,
    val peakLinear: Float
)

/**
 * Pure-Kotlin ITU-R BS.1770-4 K-weighted integrated loudness meter and podcast master normalizer.
 *
 * Implements the two-stage K-weighting cascade (Stage 1 acoustic pre-filter high-shelf +
 * Stage 2 RLB high-pass filter) computed via exact bilinear transform for any sample rate
 * (24 kHz, 44.1 kHz, 48 kHz, etc.), followed by 400 ms overlapping block gating
 * (-70 LUFS absolute gate, -10 LU relative gate) and a soft-knee -1.0 dBTP peak limiter.
 */
object LoudnessNormalizer {

    const val TARGET_PODCAST_LUFS: Double = -16.0
    const val MAX_TRUE_PEAK_LINEAR: Float = 0.89125f // -1.0 dBFS ceiling
    private const val ABSOLUTE_GATE_LUFS: Double = -70.0
    private const val RELATIVE_GATE_OFFSET_LU: Double = 10.0

    private data class BiquadCoeffs(
        val b0: Double,
        val b1: Double,
        val b2: Double,
        val a1: Double,
        val a2: Double
    )

    /**
     * Measures ITU-R BS.1770-4 K-weighted integrated loudness in LUFS for mono PCM in [-1, 1].
     */
    fun measureIntegratedLufs(samples: FloatArray, sampleRate: Int): Double {
        if (samples.isEmpty() || sampleRate <= 0) return ABSOLUTE_GATE_LUFS

        val kWeighted = applyKWeighting(samples, sampleRate)
        val blockSize = (sampleRate * 0.400).toInt().coerceAtLeast(1) // 400 ms gating block
        val hopSize = (sampleRate * 0.100).toInt().coerceAtLeast(1)   // 100 ms hop (75% overlap)

        if (kWeighted.size < blockSize) {
            val meanSq = meanSquare(kWeighted, 0, kWeighted.size)
            return energyToLufs(meanSq)
        }

        val blockEnergies = ArrayList<Double>((kWeighted.size - blockSize) / hopSize + 1)
        var start = 0
        while (start + blockSize <= kWeighted.size) {
            blockEnergies.add(meanSquare(kWeighted, start, blockSize))
            start += hopSize
        }

        // Step 1: Absolute gate (> -70 LUFS)
        val absGated = blockEnergies.filter { energyToLufs(it) > ABSOLUTE_GATE_LUFS }
        if (absGated.isEmpty()) {
            val fallbackMeanSq = meanSquare(kWeighted, 0, kWeighted.size)
            return energyToLufs(fallbackMeanSq)
        }

        // Step 2: Relative gate (> ungated_abs_loudness - 10 LU)
        val absMeanEnergy = absGated.average()
        val relativeThresholdLufs = energyToLufs(absMeanEnergy) - RELATIVE_GATE_OFFSET_LU
        val relGated = absGated.filter { energyToLufs(it) > relativeThresholdLufs }
        val finalMeanEnergy = if (relGated.isNotEmpty()) relGated.average() else absMeanEnergy
        return energyToLufs(finalMeanEnergy)
    }

    /**
     * Normalizes mono PCM in-place to [targetLufs] (default -16.0 LUFS for podcasts) while
     * softly limiting transients to <= [maxPeakLinear] (-1.0 dBTP) to prevent digital clipping.
     */
    fun normalizeToLufsInPlace(
        samples: FloatArray,
        sampleRate: Int,
        targetLufs: Double = TARGET_PODCAST_LUFS,
        maxPeakLinear: Float = MAX_TRUE_PEAK_LINEAR
    ): LoudnessResult {
        if (samples.isEmpty() || sampleRate <= 0) {
            return LoudnessResult(ABSOLUTE_GATE_LUFS, ABSOLUTE_GATE_LUFS, 0.0, 0f)
        }

        val beforeLufs = measureIntegratedLufs(samples, sampleRate)
        if (beforeLufs <= -65.0) {
            return LoudnessResult(beforeLufs, beforeLufs, 0.0, peakAbs(samples))
        }

        val gainDb = (targetLufs - beforeLufs).coerceIn(-24.0, 24.0)
        val linearGain = 10.0.pow(gainDb / 20.0).toFloat()
        applyGainAndSoftLimiterInPlace(samples, linearGain, maxPeakLinear)

        var afterLufs = measureIntegratedLufs(samples, sampleRate)
        var totalGainDb = gainDb

        // If soft peak limiting reduced integrated loudness noticeably, do one bounded makeup trim.
        val residualDb = targetLufs - afterLufs
        if (abs(residualDb) in 0.6..6.0) {
            val trimDb = residualDb.coerceIn(-4.0, 4.0)
            val trimGain = 10.0.pow(trimDb / 20.0).toFloat()
            applyGainAndSoftLimiterInPlace(samples, trimGain, maxPeakLinear)
            afterLufs = measureIntegratedLufs(samples, sampleRate)
            totalGainDb += trimDb
        }

        return LoudnessResult(
            measuredBeforeLufs = beforeLufs,
            measuredAfterLufs = afterLufs,
            appliedGainDb = totalGainDb,
            peakLinear = peakAbs(samples)
        )
    }

    private fun applyGainAndSoftLimiterInPlace(
        samples: FloatArray,
        linearGain: Float,
        ceiling: Float
    ) {
        val safeCeiling = ceiling.coerceIn(0.5f, 0.99f)
        val kneeStart = safeCeiling * 0.88f
        val kneeHeadroom = (safeCeiling - kneeStart).coerceAtLeast(1e-4f)

        for (i in samples.indices) {
            val x = samples[i] * linearGain
            val ax = abs(x)
            samples[i] = if (ax <= kneeStart) {
                x
            } else {
                val excess = ((ax - kneeStart) / kneeHeadroom).toDouble()
                val limited = kneeStart + kneeHeadroom * tanh(excess).toFloat()
                sign(x) * limited.coerceAtMost(safeCeiling)
            }
        }
    }

    private fun applyKWeighting(samples: FloatArray, sampleRate: Int): DoubleArray {
        val stage1 = highShelfPreFilterCoeffs(sampleRate.toDouble())
        val stage2 = rlbHighPassCoeffs(sampleRate.toDouble())

        val out = DoubleArray(samples.size)
        // Transposed Direct Form II for numerical stability across long podcast tracks
        var s1z1 = 0.0
        var s1z2 = 0.0
        var s2z1 = 0.0
        var s2z2 = 0.0

        for (i in samples.indices) {
            val x = samples[i].toDouble()
            val y1 = stage1.b0 * x + s1z1
            s1z1 = stage1.b1 * x - stage1.a1 * y1 + s1z2
            s1z2 = stage1.b2 * x - stage1.a2 * y1

            val y2 = stage2.b0 * y1 + s2z1
            s2z1 = stage2.b1 * y1 - stage2.a1 * y2 + s2z2
            s2z2 = stage2.b2 * y1 - stage2.a2 * y2

            out[i] = y2
        }
        return out
    }

    /**
     * ITU-R BS.1770-4 Stage 1 acoustic head-model high-shelf filter (+4 dB above ~1.68 kHz).
     */
    private fun highShelfPreFilterCoeffs(fs: Double): BiquadCoeffs {
        val db = 3.999843853973347
        val f0 = 1681.974450955533
        val q = 0.7071752369554196
        val k = tan(PI * f0 / fs)
        val vh = 10.0.pow(db / 20.0)
        val vb = vh.pow(0.4996667741545416)
        val a0 = 1.0 + k / q + k * k
        return BiquadCoeffs(
            b0 = (vh + vb * k / q + k * k) / a0,
            b1 = 2.0 * (k * k - vh) / a0,
            b2 = (vh - vb * k / q + k * k) / a0,
            a1 = 2.0 * (k * k - 1.0) / a0,
            a2 = (1.0 - k / q + k * k) / a0
        )
    }

    /**
     * ITU-R BS.1770-4 Stage 2 RLB (Revised Low-frequency B-weighting) high-pass filter (~38 Hz).
     */
    private fun rlbHighPassCoeffs(fs: Double): BiquadCoeffs {
        val f0 = 38.13547087602444
        val q = 0.5003270373238773
        val k = tan(PI * f0 / fs)
        val a0 = 1.0 + k / q + k * k
        return BiquadCoeffs(
            b0 = 1.0 / a0,
            b1 = -2.0 / a0,
            b2 = 1.0 / a0,
            a1 = 2.0 * (k * k - 1.0) / a0,
            a2 = (1.0 - k / q + k * k) / a0
        )
    }

    private fun meanSquare(data: DoubleArray, start: Int, count: Int): Double {
        var sum = 0.0
        for (i in start until start + count) {
            val v = data[i]
            sum += v * v
        }
        return sum / count.coerceAtLeast(1)
    }

    private fun energyToLufs(meanSq: Double): Double {
        if (meanSq <= 1e-12) return ABSOLUTE_GATE_LUFS
        return (-0.691 + 10.0 * log10(meanSq)).coerceAtLeast(ABSOLUTE_GATE_LUFS)
    }

    private fun peakAbs(samples: FloatArray): Float {
        var peak = 0f
        for (v in samples) {
            val a = abs(v)
            if (a > peak) peak = a
        }
        return peak
    }
}
