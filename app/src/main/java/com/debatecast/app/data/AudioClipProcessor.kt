package com.debatecast.app.data

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

data class DecodedAudio(
    val samples: FloatArray,
    val sampleRate: Int
)

/**
 * Pure Android audio processing utility (zero external FFmpeg dependency):
 * - Decodes MP3/M4A/AAC/OGG/OPUS/FLAC/WAV via MediaExtractor + MediaCodec
 * - Fast-path PCM WAV read/write
 * - Resampling, DC-offset removal, speech-energy clean-window selection, RMS/peak normalization
 * - AAC M4A encoding for compact podcast episodes
 */
object AudioClipProcessor {

    const val TARGET_VOICE_SAMPLE_RATE = 24000

    fun decodeAudioFile(
        file: File,
        trimStartSec: Float = 0f,
        maxDurationSec: Float = 25f
    ): DecodedAudio {
        if (isWavFile(file)) {
            return readWav(file, trimStartSec, maxDurationSec)
        }
        return decodeWithMediaCodec(file, trimStartSec, maxDurationSec)
    }

    private fun isWavFile(file: File): Boolean {
        if (!file.exists() || file.length() < 44L) return false
        val header = ByteArray(12)
        FileInputStream(file).use { it.read(header) }
        return header[0] == 'R'.code.toByte() &&
            header[1] == 'I'.code.toByte() &&
            header[2] == 'F'.code.toByte() &&
            header[3] == 'F'.code.toByte() &&
            header[8] == 'W'.code.toByte() &&
            header[9] == 'A'.code.toByte() &&
            header[10] == 'V'.code.toByte() &&
            header[11] == 'E'.code.toByte()
    }

    fun readWav(
        file: File,
        trimStartSec: Float = 0f,
        maxDurationSec: Float = 600f
    ): DecodedAudio {
        val bytes = file.readBytes()
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        if (bytes.size < 44) throw IllegalArgumentException("Invalid WAV file: too short")

        var channels = 1
        var sampleRate = 24000
        var bitsPerSample = 16
        var dataOffset = -1
        var dataSize = 0

        var pos = 12
        while (pos + 8 <= bytes.size) {
            val chunkId = String(bytes, pos, 4)
            val chunkSize = buf.getInt(pos + 4)
            pos += 8
            when (chunkId) {
                "fmt " -> {
                    channels = buf.getShort(pos + 2).toInt()
                    sampleRate = buf.getInt(pos + 4)
                    bitsPerSample = buf.getShort(pos + 14).toInt()
                }
                "data" -> {
                    dataOffset = pos
                    dataSize = min(chunkSize, bytes.size - pos)
                    break
                }
            }
            pos += chunkSize + (chunkSize % 2)
        }

        if (dataOffset < 0 || dataSize <= 0) {
            throw IllegalArgumentException("WAV file missing data chunk")
        }

        val bytesPerSample = (bitsPerSample / 8).coerceAtLeast(1)
        val totalFrames = dataSize / (bytesPerSample * channels)
        val startFrame = (trimStartSec * sampleRate).toInt().coerceIn(0, totalFrames)
        val maxFrames = (maxDurationSec * sampleRate).toInt().coerceAtLeast(1)
        val countFrames = min(totalFrames - startFrame, maxFrames)
        val out = FloatArray(countFrames)

        for (i in 0 until countFrames) {
            val framePos = dataOffset + (startFrame + i) * channels * bytesPerSample
            var sum = 0f
            for (c in 0 until channels) {
                val samplePos = framePos + c * bytesPerSample
                val v = when (bitsPerSample) {
                    16 -> buf.getShort(samplePos).toFloat() / 32768f
                    32 -> buf.getFloat(samplePos)
                    else -> ((bytes[samplePos].toInt() and 0xFF) - 128) / 128f
                }
                sum += v
            }
            out[i] = sum / channels
        }
        return DecodedAudio(out, sampleRate)
    }

    private fun decodeWithMediaCodec(
        file: File,
        trimStartSec: Float,
        maxDurationSec: Float
    ): DecodedAudio {
        val extractor = MediaExtractor()
        extractor.setDataSource(file.absolutePath)

        var audioTrack = -1
        var format: MediaFormat? = null
        for (i in 0 until extractor.trackCount) {
            val f = extractor.getTrackFormat(i)
            val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith("audio/")) {
                audioTrack = i
                format = f
                break
            }
        }
        if (audioTrack < 0 || format == null) {
            extractor.release()
            throw IllegalStateException("No audio track found in ${file.name}")
        }

        extractor.selectTrack(audioTrack)
        if (trimStartSec > 0.1f) {
            extractor.seekTo((trimStartSec * 1_000_000L).toLong(), MediaExtractor.SEEK_TO_CLOSEST_SYNC)
        }

        val mime = format.getString(MediaFormat.KEY_MIME)!!
        var sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        var channelCount = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)

        val codec = MediaCodec.createDecoderByType(mime)
        codec.configure(format, null, null, 0)
        codec.start()

        val collected = ArrayList<FloatArray>()
        var totalSamples = 0
        val maxSamplesEstimate = (maxDurationSec * sampleRate * 1.25f).toInt()
        val info = MediaCodec.BufferInfo()
        var sawInputEOS = false
        var sawOutputEOS = false

        try {
            while (!sawOutputEOS && totalSamples < maxSamplesEstimate) {
                if (!sawInputEOS) {
                    val inIdx = codec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)!!
                        val sampleSize = extractor.readSampleData(inBuf, 0)
                        if (sampleSize < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            sawInputEOS = true
                        } else {
                            codec.queueInputBuffer(inIdx, 0, sampleSize, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(info, 10_000)
                when {
                    outIdx >= 0 -> {
                        val outBuf = codec.getOutputBuffer(outIdx)!!
                        if (info.size > 0) {
                            outBuf.position(info.offset)
                            outBuf.limit(info.offset + info.size)
                            val shortCount = info.size / 2
                            val frameCount = shortCount / channelCount.coerceAtLeast(1)
                            val mono = FloatArray(frameCount)
                            val shortBuf = outBuf.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                            for (i in 0 until frameCount) {
                                var sum = 0f
                                for (c in 0 until channelCount) {
                                    sum += shortBuf.get() / 32768f
                                }
                                mono[i] = sum / channelCount
                            }
                            collected.add(mono)
                            totalSamples += frameCount
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            sawOutputEOS = true
                        }
                    }
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val newFmt = codec.outputFormat
                        if (newFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            sampleRate = newFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        }
                        if (newFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            channelCount = newFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        }
                    }
                }
            }
        } finally {
            codec.stop()
            codec.release()
            extractor.release()
        }

        val cappedSamples = min(totalSamples, (maxDurationSec * sampleRate).toInt())
        val merged = FloatArray(cappedSamples)
        var offset = 0
        for (chunk in collected) {
            val toCopy = min(chunk.size, cappedSamples - offset)
            if (toCopy <= 0) break
            System.arraycopy(chunk, 0, merged, offset, toCopy)
            offset += toCopy
        }
        return DecodedAudio(merged, sampleRate)
    }

    /**
     * Cleans and prepares a voice reference clip for Pocket TTS:
     * 1. Resamples to 24 kHz mono
     * 2. Removes DC offset
     * 3. Selects the cleanest continuous speech window (default 10-13 seconds)
     * 4. Normalizes loudness smoothly without clipping
     */
    fun prepareVoiceReference(
        input: DecodedAudio,
        targetDurationSec: Float = 12f,
        autoSelectBestWindow: Boolean = false
    ): DecodedAudio {
        val resampled = resampleLinear(input.samples, input.sampleRate, TARGET_VOICE_SAMPLE_RATE)
        if (resampled.isEmpty()) return DecodedAudio(FloatArray(0), TARGET_VOICE_SAMPLE_RATE)

        removeDcOffsetInPlace(resampled)

        val targetSamples = (targetDurationSec * TARGET_VOICE_SAMPLE_RATE).toInt()
        val window = if (autoSelectBestWindow && resampled.size > targetSamples) {
            selectCleanestSpeechWindow(resampled, TARGET_VOICE_SAMPLE_RATE, targetSamples)
        } else {
            val trimmed = trimLeadingTrailingSilence(resampled, TARGET_VOICE_SAMPLE_RATE)
            if (trimmed.size > targetSamples) trimmed.copyOfRange(0, targetSamples) else trimmed
        }

        normalizeSpeechInPlace(window)
        applyFadeInOutInPlace(window, (0.015f * TARGET_VOICE_SAMPLE_RATE).toInt())
        return DecodedAudio(window, TARGET_VOICE_SAMPLE_RATE)
    }

    /**
     * Slices exact [startSec, endSec] range from decoded PCM samples without seek-frame drift.
     */
    fun sliceSamples(input: DecodedAudio, startSec: Float, endSec: Float): DecodedAudio {
        if (input.samples.isEmpty() || endSec <= startSec) return input
        val startIdx = (startSec * input.sampleRate).toInt().coerceIn(0, input.samples.size)
        val endIdx = (endSec * input.sampleRate).toInt().coerceIn(startIdx, input.samples.size)
        if (endIdx - startIdx < input.sampleRate) return input
        return DecodedAudio(input.samples.copyOfRange(startIdx, endIdx), input.sampleRate)
    }

    /**
     * Prepares a verified reference clip for ZipVoice while preserving exact start/end
     * boundaries so the audio stays 100% aligned with its verified reference transcript.
     */
    fun prepareExactVoiceReference(input: DecodedAudio): DecodedAudio {
        val resampled = resampleLinear(input.samples, input.sampleRate, TARGET_VOICE_SAMPLE_RATE)
        if (resampled.isEmpty()) return DecodedAudio(FloatArray(0), TARGET_VOICE_SAMPLE_RATE)
        removeDcOffsetInPlace(resampled)
        normalizeSpeechInPlace(resampled, targetRms = 0.14f, maxPeak = 0.92f)
        applyFadeInOutInPlace(resampled, (0.010f * TARGET_VOICE_SAMPLE_RATE).toInt())
        return DecodedAudio(resampled, TARGET_VOICE_SAMPLE_RATE)
    }

    /**
     * Picks the window with the highest ratio of active, steady speech frames
     * (penalizing dead silence, music-like flat noise, or harsh clipping).
     */
    fun selectCleanestSpeechWindow(
        samples: FloatArray,
        sampleRate: Int,
        windowSamples: Int
    ): FloatArray {
        if (samples.size <= windowSamples) return samples.copyOf()
        val frameSize = (sampleRate * 0.05f).toInt().coerceAtLeast(1) // 50ms frames
        val frameCount = samples.size / frameSize
        val frameRms = FloatArray(frameCount)
        val frameClipped = FloatArray(frameCount)

        for (f in 0 until frameCount) {
            val start = f * frameSize
            var sumSq = 0.0
            var clips = 0
            for (i in start until start + frameSize) {
                val v = samples[i]
                sumSq += v * v
                if (abs(v) > 0.96f) clips++
            }
            frameRms[f] = sqrt(sumSq / frameSize).toFloat()
            frameClipped[f] = clips.toFloat() / frameSize
        }

        val winFrames = (windowSamples / frameSize).coerceIn(1, frameCount)
        var bestStartFrame = 0
        var bestScore = Float.NEGATIVE_INFINITY

        val stepFrames = max(1, (sampleRate * 0.5f).toInt() / frameSize)
        var s = 0
        while (s + winFrames <= frameCount) {
            var activeFrames = 0
            var quietFrames = 0
            var clipPenalty = 0f
            var meanRms = 0f
            for (f in s until s + winFrames) {
                val r = frameRms[f]
                meanRms += r
                if (r > 0.025f) activeFrames++
                if (r < 0.008f) quietFrames++
                clipPenalty += frameClipped[f]
            }
            meanRms /= winFrames
            val activeRatio = activeFrames.toFloat() / winFrames
            val pauseRatio = quietFrames.toFloat() / winFrames
            // Natural speech has ~65-90% active frames and ~10-25% short breath pauses
            val speechNaturalness = activeRatio - abs(pauseRatio - 0.15f) * 0.6f
            val score = speechNaturalness + min(meanRms * 3f, 0.45f) - clipPenalty * 8f
            if (score > bestScore) {
                bestScore = score
                bestStartFrame = s
            }
            s += stepFrames
        }

        val startSample = bestStartFrame * frameSize
        val endSample = min(startSample + windowSamples, samples.size)
        return samples.copyOfRange(startSample, endSample)
    }

    fun trimLeadingTrailingSilence(samples: FloatArray, sampleRate: Int): FloatArray {
        val threshold = 0.012f
        val pad = (0.08f * sampleRate).toInt()
        var start = 0
        while (start < samples.size && abs(samples[start]) < threshold) start++
        var end = samples.size - 1
        while (end > start && abs(samples[end]) < threshold) end--
        val s = (start - pad).coerceAtLeast(0)
        val e = (end + pad).coerceAtMost(samples.size)
        return if (e - s < sampleRate) samples.copyOf() else samples.copyOfRange(s, e)
    }

    fun resampleLinear(input: FloatArray, fromRate: Int, toRate: Int): FloatArray {
        if (fromRate == toRate || input.isEmpty()) return input.copyOf()
        val ratio = fromRate.toDouble() / toRate.toDouble()
        val outLen = (input.size / ratio).toInt().coerceAtLeast(1)
        val out = FloatArray(outLen)
        for (i in 0 until outLen) {
            val srcPos = i * ratio
            val idx = srcPos.toInt()
            val frac = (srcPos - idx).toFloat()
            val a = input[idx.coerceIn(0, input.lastIndex)]
            val b = input[(idx + 1).coerceIn(0, input.lastIndex)]
            out[i] = a + (b - a) * frac
        }
        return out
    }

    fun removeDcOffsetInPlace(samples: FloatArray) {
        if (samples.isEmpty()) return
        var sum = 0.0
        for (v in samples) sum += v
        val mean = (sum / samples.size).toFloat()
        for (i in samples.indices) samples[i] -= mean
    }

    fun normalizeSpeechInPlace(samples: FloatArray, targetRms: Float = 0.14f, maxPeak: Float = 0.92f) {
        if (samples.isEmpty()) return
        var sumSq = 0.0
        var peak = 0f
        for (v in samples) {
            sumSq += v * v
            val a = abs(v)
            if (a > peak) peak = a
        }
        val rms = sqrt(sumSq / samples.size).toFloat()
        if (rms < 1e-6f || peak < 1e-6f) return
        val gain = min(targetRms / rms, maxPeak / peak).coerceAtMost(8f)
        for (i in samples.indices) {
            samples[i] = (samples[i] * gain).coerceIn(-0.98f, 0.98f)
        }
    }

    fun applyFadeInOutInPlace(samples: FloatArray, fadeSamples: Int) {
        val n = min(fadeSamples, samples.size / 4)
        if (n <= 1) return
        for (i in 0 until n) {
            val g = i.toFloat() / n
            samples[i] *= g
            samples[samples.size - 1 - i] *= g
        }
    }

    fun writeWav16BitMono(file: File, samples: FloatArray, sampleRate: Int) {
        file.parentFile?.mkdirs()
        val dataSize = samples.size * 2
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray())
            putInt(36 + dataSize)
            put("WAVE".toByteArray())
            put("fmt ".toByteArray())
            putInt(16) // PCM chunk size
            putShort(1) // PCM format
            putShort(1) // mono
            putInt(sampleRate)
            putInt(sampleRate * 2) // byte rate
            putShort(2) // block align
            putShort(16) // bits per sample
            put("data".toByteArray())
            putInt(dataSize)
        }
        val pcmBytes = ByteArray(dataSize)
        val pcmBuf = ByteBuffer.wrap(pcmBytes).order(ByteOrder.LITTLE_ENDIAN)
        for (s in samples) {
            val clamped = (s.coerceIn(-1f, 1f) * 32767f).toInt().toShort()
            pcmBuf.putShort(clamped)
        }
        FileOutputStream(file).use { out ->
            out.write(header.array())
            out.write(pcmBytes)
        }
    }

    /**
     * Encodes mono FloatArray PCM to a compact, universally playable AAC M4A file.
     * Falls back to WAV if the hardware AAC encoder is unavailable.
     */
    fun encodeToM4aOrWav(
        targetM4aFile: File,
        samples: FloatArray,
        sampleRate: Int,
        bitRate: Int = 128_000
    ): File {
        targetM4aFile.parentFile?.mkdirs()
        return try {
            encodeAacM4a(targetM4aFile, samples, sampleRate, bitRate)
            if (targetM4aFile.exists() && targetM4aFile.length() > 1024L) {
                targetM4aFile
            } else {
                val wav = File(targetM4aFile.parentFile, targetM4aFile.nameWithoutExtension + ".wav")
                writeWav16BitMono(wav, samples, sampleRate)
                wav
            }
        } catch (_: Throwable) {
            val wav = File(targetM4aFile.parentFile, targetM4aFile.nameWithoutExtension + ".wav")
            writeWav16BitMono(wav, samples, sampleRate)
            wav
        }
    }

    private fun encodeAacM4a(
        outputFile: File,
        samples: FloatArray,
        sampleRate: Int,
        bitRate: Int
    ) {
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 1).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        }

        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()

        val muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var trackIndex = -1
        var muxerStarted = false
        val info = MediaCodec.BufferInfo()

        val totalSamples = samples.size
        var sampleCursor = 0
        var inputDone = false
        var outputDone = false
        val chunkSamples = 2048

        try {
            while (!outputDone) {
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)!!
                        inBuf.clear()
                        if (sampleCursor >= totalSamples) {
                            val ptsUs = sampleCursor * 1_000_000L / sampleRate
                            codec.queueInputBuffer(inIdx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            val maxByBuf = (inBuf.remaining() / 2).coerceAtLeast(1)
                            val count = min(min(chunkSamples, maxByBuf), totalSamples - sampleCursor)
                            val ptsUs = sampleCursor * 1_000_000L / sampleRate
                            val byteBuf = inBuf.order(ByteOrder.LITTLE_ENDIAN)
                            for (i in 0 until count) {
                                val v = (samples[sampleCursor + i].coerceIn(-1f, 1f) * 32767f).toInt().toShort()
                                byteBuf.putShort(v)
                            }
                            codec.queueInputBuffer(inIdx, 0, count * 2, ptsUs, 0)
                            sampleCursor += count
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(info, 10_000)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        trackIndex = muxer.addTrack(codec.outputFormat)
                        muxer.start()
                        muxerStarted = true
                    }
                    outIdx >= 0 -> {
                        val outBuf = codec.getOutputBuffer(outIdx)!!
                        if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                            info.size = 0
                        }
                        if (info.size > 0 && muxerStarted) {
                            outBuf.position(info.offset)
                            outBuf.limit(info.offset + info.size)
                            muxer.writeSampleData(trackIndex, outBuf, info)
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputDone = true
                        }
                    }
                }
            }
        } finally {
            try {
                codec.stop()
            } catch (_: Exception) {
            }
            try {
                codec.release()
            } catch (_: Exception) {
            }
            if (muxerStarted) {
                try {
                    muxer.stop()
                } catch (_: Exception) {
                }
            }
            try {
                muxer.release()
            } catch (_: Exception) {
            }
        }
    }
}
