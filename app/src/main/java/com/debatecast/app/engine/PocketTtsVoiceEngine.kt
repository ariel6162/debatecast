package com.debatecast.app.engine

import com.debatecast.app.data.AudioClipProcessor
import com.debatecast.app.data.DecodedAudio
import com.debatecast.app.model.DialogueTurn
import com.debatecast.app.util.AppLogger
import com.k2fsa.sherpa.onnx.GenerationConfig
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsPocketModelConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.min

data class VoicedEpisodeResult(
    val audioFile: File,
    val durationMs: Long,
    val timedTurns: List<DialogueTurn>
)

/**
 * On-device zero-shot voice cloning engine using sherpa-onnx v2.0.3 + Kyutai Pocket TTS INT8.
 * - Caches speaker embeddings in memory across all turns (fast multi-speaker podcasts)
 * - Splits long turns at natural sentence boundaries for crisp prosody
 * - Tracks exact [startMs, endMs] timestamps per turn for live synced transcript playback
 * - Encodes final podcast episode to compact AAC M4A (with WAV fallback)
 */
class PocketTtsVoiceEngine {

    companion object {
        const val FILE_LM_FLOW = "lm_flow.int8.onnx"
        const val FILE_LM_MAIN = "lm_main.int8.onnx"
        const val FILE_ENCODER = "encoder.onnx"
        const val FILE_DECODER = "decoder.int8.onnx"
        const val FILE_TEXT_CONDITIONER = "text_conditioner.onnx"
        const val FILE_VOCAB = "vocab.json"
        const val FILE_TOKEN_SCORES = "token_scores.json"

        val EXPECTED_FILES = listOf(
            FILE_LM_FLOW,
            FILE_LM_MAIN,
            FILE_ENCODER,
            FILE_DECODER,
            FILE_TEXT_CONDITIONER,
            FILE_VOCAB,
            FILE_TOKEN_SCORES
        )
    }

    suspend fun synthesizeEpisode(
        pocketModelDir: File,
        turns: List<DialogueTurn>,
        speakerReferences: Map<String, DecodedAudio>,
        outputM4aFile: File,
        onLineProgress: (turnIndex: Int, totalTurns: Int, speakerName: String) -> Unit = { _, _, _ -> }
    ): VoicedEpisodeResult = withContext(Dispatchers.Default) {
        val missing = EXPECTED_FILES.filter { name ->
            val f = File(pocketModelDir, name)
            !f.exists() || f.length() <= 0L
        }
        if (missing.isNotEmpty()) {
            throw IllegalStateException("Pocket TTS missing files in ${pocketModelDir.name}: $missing")
        }

        val pocketConfig = OfflineTtsPocketModelConfig(
            lmFlow = File(pocketModelDir, FILE_LM_FLOW).absolutePath,
            lmMain = File(pocketModelDir, FILE_LM_MAIN).absolutePath,
            encoder = File(pocketModelDir, FILE_ENCODER).absolutePath,
            decoder = File(pocketModelDir, FILE_DECODER).absolutePath,
            textConditioner = File(pocketModelDir, FILE_TEXT_CONDITIONER).absolutePath,
            vocabJson = File(pocketModelDir, FILE_VOCAB).absolutePath,
            tokenScoresJson = File(pocketModelDir, FILE_TOKEN_SCORES).absolutePath,
            voiceEmbeddingCacheCapacity = 50
        )

        AppLogger.i("PocketTTS", "Creating OfflineTts with all 7 verified files in ${pocketModelDir.absolutePath}")
        val ttsConfig = OfflineTtsConfig(
            model = OfflineTtsModelConfig(
                pocket = pocketConfig,
                numThreads = 4,
                debug = false,
                provider = "cpu"
            ),
            maxNumSentences = 1,
            silenceScale = 0.2f
        )

        val tts = OfflineTts(assetManager = null, config = ttsConfig)
        AppLogger.i("PocketTTS", "OfflineTts created cleanly (sampleRate=${tts.sampleRate()})")
        try {
            val outSampleRate = tts.sampleRate().takeIf { it > 0 } ?: 24000
            val pauseBetweenTurns = FloatArray((outSampleRate * 0.42f).toInt())
            val pauseBetweenSentences = FloatArray((outSampleRate * 0.16f).toInt())
            val allChunks = ArrayList<FloatArray>()
            var totalSampleCursor = 0L
            val timedTurns = ArrayList<DialogueTurn>(turns.size)

            for ((idx, turn) in turns.withIndex()) {
                onLineProgress(idx + 1, turns.size, turn.speakerName)

                val ref = speakerReferences[turn.speakerId]
                    ?: speakerReferences.values.firstOrNull()
                    ?: throw IllegalStateException("No voice reference audio available for ${turn.speakerName}")

                val startMs = totalSampleCursor * 1000L / outSampleRate
                val sentences = splitIntoNaturalChunks(turn.text)

                for ((sIdx, sentence) in sentences.withIndex()) {
                    val genCfg = GenerationConfig(
                        silenceScale = 0.18f,
                        speed = 1.0f,
                        referenceAudio = ref.samples,
                        referenceSampleRate = ref.sampleRate,
                        numSteps = 6
                    )
                    val audio = tts.generateWithConfig(text = sentence, config = genCfg)
                    val seg = audio.samples.copyOf()
                    if (seg.isNotEmpty()) {
                        AudioClipProcessor.removeDcOffsetInPlace(seg)
                        AudioClipProcessor.normalizeSpeechInPlace(seg, targetRms = 0.15f, maxPeak = 0.90f)
                        AudioClipProcessor.applyFadeInOutInPlace(seg, (outSampleRate * 0.012f).toInt())
                        allChunks.add(seg)
                        totalSampleCursor += seg.size
                    }
                    if (sIdx < sentences.lastIndex) {
                        allChunks.add(pauseBetweenSentences)
                        totalSampleCursor += pauseBetweenSentences.size
                    }
                }

                val endMs = totalSampleCursor * 1000L / outSampleRate
                timedTurns.add(turn.copy(startMs = startMs, endMs = endMs))

                if (idx < turns.lastIndex) {
                    allChunks.add(pauseBetweenTurns)
                    totalSampleCursor += pauseBetweenTurns.size
                }
            }

            // Merge full podcast PCM track
            val totalLen = totalSampleCursor.toInt()
            val fullTrack = FloatArray(totalLen)
            var offset = 0
            for (chunk in allChunks) {
                val n = min(chunk.size, totalLen - offset)
                if (n <= 0) break
                System.arraycopy(chunk, 0, fullTrack, offset, n)
                offset += n
            }

            val finalFile = AudioClipProcessor.encodeToM4aOrWav(
                targetM4aFile = outputM4aFile,
                samples = fullTrack,
                sampleRate = outSampleRate
            )
            val durationMs = totalSampleCursor * 1000L / outSampleRate
            VoicedEpisodeResult(
                audioFile = finalFile,
                durationMs = durationMs,
                timedTurns = timedTurns
            )
        } finally {
            tts.release()
        }
    }

    /**
     * Splits text into 1-2 sentence chunks (<= 220 chars) so Pocket TTS keeps natural cadence.
     */
    internal fun splitIntoNaturalChunks(text: String): List<String> {
        val cleaned = text.replace(Regex("\\s+"), " ").trim()
        if (cleaned.length <= 210) return listOf(cleaned)
        val sentences = cleaned.split(Regex("(?<=[.!?])\\s+")).filter { it.isNotBlank() }
        if (sentences.size <= 1) return listOf(cleaned)

        val chunks = mutableListOf<String>()
        val buf = StringBuilder()
        for (s in sentences) {
            if (buf.isNotEmpty() && buf.length + s.length + 1 > 210) {
                chunks.add(buf.toString().trim())
                buf.clear()
            }
            if (buf.isNotEmpty()) buf.append(' ')
            buf.append(s)
        }
        if (buf.isNotEmpty()) chunks.add(buf.toString().trim())
        return chunks
    }
}
