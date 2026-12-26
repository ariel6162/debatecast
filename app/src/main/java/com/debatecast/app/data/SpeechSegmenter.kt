package com.debatecast.app.data

import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

data class SpeechSegmenterConfig(
    val minSegmentSec: Float = 5.0f,
    val maxSegmentSec: Float = 15.0f,
    val preferredSegmentSec: Float = 9.0f,
    val frameDurationMs: Int = 25,
    val maxBridgePauseMs: Int = 350,
    val minSnrDb: Float = 12.0f,
    val idealSnrDb: Float = 18.0f,
    val maxClippingRatio: Float = 0.03f,
    val minSpeechActiveRatio: Float = 0.45f,
    val maxZeroCrossingRate: Float = 0.35f,
    val minZeroCrossingRate: Float = 0.005f,
    val minEnergyCvForSpeech: Float = 0.12f,
    val maxContinuousFullEnergyRatio: Float = 0.96f,
    val speechThresholdMultiplier: Float = 2.5f
)

data class SegmentationOutcome(
    val segments: List<SpeechSegment>,
    val usedRelaxedConfig: Boolean,
    val strictRejectionCounts: Map<String, Int>,
    val relaxedRejectionCounts: Map<String, Int> = emptyMap()
) {
    val activeRejectionCounts: Map<String, Int>
        get() = if (relaxedRejectionCounts.isNotEmpty()) relaxedRejectionCounts else strictRejectionCounts
}

data class SpeechSegment(
    val startSample: Int,
    val endSample: Int,
    val startSec: Float,
    val endSec: Float,
    val durationSec: Float,
    val snrDb: Float,
    val speechActiveRatio: Float,
    val meanZcr: Float,
    val energyCv: Float,
    val clippingRatio: Float,
    val qualityScore: Float,
    val rejectionReason: String? = null
) {
    val isAccepted: Boolean get() = rejectionReason == null
}

/**
 * Pure PCM speech segmentation and quality gate:
 * - Adaptive noise-floor VAD segmentation (bridging natural brief pauses)
 * - Slices clean 5-15s candidate windows
 * - Estimates SNR in dB
 * - Rejects music/overlap-like flat walls of sound, broadband noise/hiss (ZCR), and clipped audio
 */
object SpeechSegmenter {

    val STRICT_CONFIG = SpeechSegmenterConfig()

    val RELAXED_CONFIG = SpeechSegmenterConfig(
        minSnrDb = 8.0f,
        minSpeechActiveRatio = 0.35f,
        minEnergyCvForSpeech = 0.06f,
        maxZeroCrossingRate = 0.42f,
        speechThresholdMultiplier = 1.8f
    )

    /**
     * Extracts clean 5-15s speech segments sorted best-first.
     */
    fun extractCleanSegments(
        samples: FloatArray,
        sampleRate: Int,
        maxSegments: Int = 4,
        config: SpeechSegmenterConfig = STRICT_CONFIG
    ): List<SpeechSegment> {
        return analyzeSegments(samples, sampleRate, config)
            .filter { it.isAccepted }
            .sortedByDescending { it.qualityScore }
            .take(maxSegments)
    }

    /**
     * Runs strict speech segmentation first; if zero segments pass, retries once with [relaxedConfig]
     * and returns full rejection-reason counts for logging and diagnostics.
     */
    fun extractCleanSegmentsWithFallback(
        samples: FloatArray,
        sampleRate: Int,
        maxSegments: Int = 4,
        strictConfig: SpeechSegmenterConfig = STRICT_CONFIG,
        relaxedConfig: SpeechSegmenterConfig = RELAXED_CONFIG
    ): SegmentationOutcome {
        val strictAnalyzed = analyzeSegments(samples, sampleRate, strictConfig)
        val strictRejections = countRejections(strictAnalyzed)
        val strictAccepted = strictAnalyzed
            .filter { it.isAccepted }
            .sortedByDescending { it.qualityScore }
            .take(maxSegments)

        if (strictAccepted.isNotEmpty()) {
            return SegmentationOutcome(
                segments = strictAccepted,
                usedRelaxedConfig = false,
                strictRejectionCounts = strictRejections
            )
        }

        val relaxedAnalyzed = analyzeSegments(samples, sampleRate, relaxedConfig)
        val relaxedRejections = countRejections(relaxedAnalyzed)
        val relaxedAccepted = relaxedAnalyzed
            .filter { it.isAccepted }
            .sortedByDescending { it.qualityScore }
            .take(maxSegments)

        return SegmentationOutcome(
            segments = relaxedAccepted,
            usedRelaxedConfig = relaxedAccepted.isNotEmpty(),
            strictRejectionCounts = strictRejections,
            relaxedRejectionCounts = relaxedRejections
        )
    }

    private fun countRejections(analyzed: List<SpeechSegment>): Map<String, Int> {
        if (analyzed.isEmpty()) return mapOf("no_5s_speech_region" to 1)
        val counts = LinkedHashMap<String, Int>()
        for (seg in analyzed) {
            val reason = seg.rejectionReason ?: continue
            counts[reason] = (counts[reason] ?: 0) + 1
        }
        return counts
    }

    /**
     * Segments PCM into 5-15s candidate windows and evaluates each window, returning both
     * accepted and rejected segments (with rejectionReason) for diagnostics & testing.
     */
    fun analyzeSegments(
        samples: FloatArray,
        sampleRate: Int,
        config: SpeechSegmenterConfig = SpeechSegmenterConfig()
    ): List<SpeechSegment> {
        if (samples.isEmpty() || sampleRate <= 0) return emptyList()

        val frameSamples = max(1, (sampleRate * config.frameDurationMs) / 1000)
        val frameCount = samples.size / frameSamples
        if (frameCount < 10) return emptyList()

        val frameRms = FloatArray(frameCount)
        val frameZcr = FloatArray(frameCount)
        val frameClip = FloatArray(frameCount)

        for (f in 0 until frameCount) {
            val base = f * frameSamples
            var sumSq = 0.0
            var crossings = 0
            var clips = 0
            var prev = samples[base]
            for (i in 0 until frameSamples) {
                val cur = samples[base + i]
                sumSq += cur * cur
                if (abs(cur) >= 0.96f) clips++
                if (i > 0 && ((cur >= 0f && prev < 0f) || (cur < 0f && prev >= 0f))) {
                    crossings++
                }
                prev = cur
            }
            frameRms[f] = sqrt(sumSq / frameSamples).toFloat()
            frameZcr[f] = crossings.toFloat() / max(1, frameSamples - 1)
            frameClip[f] = clips.toFloat() / frameSamples
        }

        // Adaptive noise floor from lower 5th percentile of frame RMS so continuous mid-episode
        // speech (where breaths/pauses are <15% of the slice) still resolves a true noise floor,
        // while flat music beds and continuous noise retain a high 5th-percentile floor.
        val sortedRms = frameRms.copyOf().apply { sort() }
        val noiseFloorIdx = ((frameCount - 1) * 0.05f).toInt().coerceIn(0, frameCount - 1)
        val noiseFloorRms = max(sortedRms[noiseFloorIdx], 1e-4f)
        val speechThreshold = max(0.015f, noiseFloorRms * config.speechThresholdMultiplier)

        // Mark active speech frames
        val active = BooleanArray(frameCount) { f -> frameRms[f] >= speechThreshold }

        // Bridge short intra-speech pauses (up to maxBridgePauseMs)
        val maxBridgeFrames = max(1, config.maxBridgePauseMs / config.frameDurationMs)
        var i = 0
        while (i < frameCount) {
            if (!active[i]) {
                val gapStart = i
                while (i < frameCount && !active[i]) i++
                val gapEnd = i
                val gapLen = gapEnd - gapStart
                if (gapStart > 0 && gapEnd < frameCount && gapLen <= maxBridgeFrames) {
                    for (k in gapStart until gapEnd) active[k] = true
                }
            } else {
                i++
            }
        }

        // Collect contiguous voiced regions
        val rawRegions = ArrayList<IntRange>()
        var idx = 0
        while (idx < frameCount) {
            if (active[idx]) {
                val s = idx
                while (idx < frameCount && active[idx]) idx++
                rawRegions.add(s until idx)
            } else {
                idx++
            }
        }

        val minFrames = max(1, ((config.minSegmentSec * 1000f) / config.frameDurationMs).toInt())
        val maxFrames = max(minFrames + 1, ((config.maxSegmentSec * 1000f) / config.frameDurationMs).toInt())
        val prefFrames = ((config.preferredSegmentSec * 1000f) / config.frameDurationMs)
            .toInt()
            .coerceIn(minFrames, maxFrames)

        // Merge nearby regions that together fit within preferredSegmentSec..maxSegmentSec
        val candidateFrameRanges = ArrayList<IntRange>()
        var rIdx = 0
        while (rIdx < rawRegions.size) {
            var curStart = rawRegions[rIdx].first
            var curEnd = rawRegions[rIdx].last + 1
            rIdx++
            while (rIdx < rawRegions.size) {
                val next = rawRegions[rIdx]
                val gap = next.first - curEnd
                val combinedLen = (next.last + 1) - curStart
                // Merge if gap <= 1.2s and combined stays within maxSegmentSec while building toward preferred length
                val maxMergeGapFrames = (1200 / config.frameDurationMs)
                if (gap <= maxMergeGapFrames && combinedLen <= maxFrames && (curEnd - curStart) < prefFrames) {
                    curEnd = next.last + 1
                    rIdx++
                } else {
                    break
                }
            }

            val totalLen = curEnd - curStart
            if (totalLen < minFrames) continue

            if (totalLen <= maxFrames) {
                candidateFrameRanges.add(curStart until curEnd)
            } else {
                // Split long continuous region into clean non-overlapping preferred-length windows
                var cursor = curStart
                while (cursor + minFrames <= curEnd) {
                    val end = min(cursor + prefFrames, curEnd)
                    if (end - cursor >= minFrames) {
                        candidateFrameRanges.add(cursor until end)
                    }
                    cursor = end
                }
            }
        }

        return candidateFrameRanges.map { range ->
            evaluateWindow(
                frameStart = range.first,
                frameEndExclusive = range.last + 1,
                frameSamples = frameSamples,
                sampleRate = sampleRate,
                frameRms = frameRms,
                frameZcr = frameZcr,
                frameClip = frameClip,
                noiseFloorRms = noiseFloorRms,
                speechThreshold = speechThreshold,
                config = config
            )
        }
    }

    /**
     * Estimates SNR in dB for a PCM window (useful for diagnostics and tests).
     */
    fun estimateSnrDb(samples: FloatArray, sampleRate: Int, frameDurationMs: Int = 25): Float {
        if (samples.isEmpty() || sampleRate <= 0) return 0f
        val frameSamples = max(1, (sampleRate * frameDurationMs) / 1000)
        val frameCount = samples.size / frameSamples
        if (frameCount < 4) return 0f
        val rmsValues = FloatArray(frameCount) { f ->
            val base = f * frameSamples
            var sumSq = 0.0
            for (i in 0 until frameSamples) {
                val v = samples[base + i]
                sumSq += v * v
            }
            sqrt(sumSq / frameSamples).toFloat()
        }
        val sorted = rmsValues.copyOf().apply { sort() }
        val noiseRms = max(sorted[((frameCount - 1) * 0.15f).toInt()], 1e-5f)
        val signalRms = max(sorted[((frameCount - 1) * 0.85f).toInt()], 1e-5f)
        return (20.0 * log10((signalRms / noiseRms).toDouble())).toFloat().coerceIn(-10f, 60f)
    }

    private fun evaluateWindow(
        frameStart: Int,
        frameEndExclusive: Int,
        frameSamples: Int,
        sampleRate: Int,
        frameRms: FloatArray,
        frameZcr: FloatArray,
        frameClip: FloatArray,
        noiseFloorRms: Float,
        speechThreshold: Float,
        config: SpeechSegmenterConfig
    ): SpeechSegment {
        val count = (frameEndExclusive - frameStart).coerceAtLeast(1)
        var activeCount = 0
        var highEnergyCount = 0
        var sumActiveRms = 0.0
        var sumActiveRmsSq = 0.0
        var sumZcr = 0.0
        var sumClip = 0.0
        var sumAllRms = 0.0

        val windowRms = FloatArray(count)
        for (i in 0 until count) {
            val f = frameStart + i
            val r = frameRms[f]
            windowRms[i] = r
            sumAllRms += r
            sumClip += frameClip[f]
            if (r >= speechThreshold) {
                activeCount++
                sumActiveRms += r
                sumActiveRmsSq += r * r
                sumZcr += frameZcr[f]
            }
        }

        val activeRatio = activeCount.toFloat() / count
        val meanAllRms = (sumAllRms / count).toFloat().coerceAtLeast(1e-5f)
        val meanActiveRms = if (activeCount > 0) (sumActiveRms / activeCount).toFloat() else meanAllRms
        val meanZcr = if (activeCount > 0) (sumZcr / activeCount).toFloat() else 0f
        val clipRatio = (sumClip / count).toFloat()

        // Measure dynamic energy variation (syllabic modulation vs flat music/overlap/tone)
        var varSum = 0.0
        for (i in 0 until count) {
            val diff = windowRms[i] - meanAllRms
            varSum += diff * diff
            if (windowRms[i] > meanAllRms * 0.72f) highEnergyCount++
        }
        val stdRms = sqrt(varSum / count).toFloat()
        val energyCv = stdRms / meanAllRms
        val continuousHighRatio = highEnergyCount.toFloat() / count

        // Estimate local noise floor inside window (5th percentile) + global floor
        val sortedWin = windowRms.copyOf().apply { sort() }
        val localNoise = max(sortedWin[((count - 1) * 0.05f).toInt()], 1e-5f)
        val effectiveNoise = min(localNoise, noiseFloorRms * 1.5f).coerceAtLeast(1e-5f)
        val snrDb = (20.0 * log10((meanActiveRms / effectiveNoise).toDouble())).toFloat().coerceIn(-10f, 60f)

        val startSample = frameStart * frameSamples
        val endSample = frameEndExclusive * frameSamples
        val startSec = startSample.toFloat() / sampleRate
        val endSec = endSample.toFloat() / sampleRate
        val durationSec = endSec - startSec

        val rejectionReason = when {
            durationSec < config.minSegmentSec -> "too_short"
            durationSec > config.maxSegmentSec + 0.5f -> "too_long"
            activeRatio < config.minSpeechActiveRatio -> "mostly_silence"
            clipRatio > config.maxClippingRatio -> "clipped"
            meanZcr > config.maxZeroCrossingRate -> "noise_or_hiss"
            meanZcr < config.minZeroCrossingRate -> "low_freq_hum"
            snrDb < config.minSnrDb -> "low_snr"
            // Flat continuous high-energy signal (music bed, sustained tone, or dense overlap)
            energyCv < config.minEnergyCvForSpeech && continuousHighRatio >= config.maxContinuousFullEnergyRatio ->
                "flat_music_or_overlap"
            else -> null
        }

        // Composite quality score favoring high SNR (>= 18 dB), natural speech modulation, clean 8-12s duration
        val snrScore = ((snrDb - config.minSnrDb) / (config.idealSnrDb - config.minSnrDb + 12f)).coerceIn(0f, 1.5f)
        val modScore = (energyCv / 0.5f).coerceIn(0f, 1.0f)
        val durPenalty = abs(durationSec - config.preferredSegmentSec) / 10f
        val activeScore = (activeRatio - abs(activeRatio - 0.78f) * 0.5f).coerceIn(0f, 1f)
        val quality = if (rejectionReason != null) {
            -1f
        } else {
            snrScore * 2.0f + modScore * 1.0f + activeScore * 0.8f - durPenalty * 0.5f - clipRatio * 10f
        }

        return SpeechSegment(
            startSample = startSample,
            endSample = endSample,
            startSec = startSec,
            endSec = endSec,
            durationSec = durationSec,
            snrDb = snrDb,
            speechActiveRatio = activeRatio,
            meanZcr = meanZcr,
            energyCv = energyCv,
            clippingRatio = clipRatio,
            qualityScore = quality,
            rejectionReason = rejectionReason
        )
    }
}
