package com.debatecast.app.engine

import com.debatecast.app.data.AudioClipProcessor
import com.debatecast.app.data.ModelDownloadManager
import com.debatecast.app.data.SpeakerIdentityVerifier
import com.debatecast.app.util.AppLogger
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File

/**
 * Abstraction for extracting L2-normalized speaker embedding vectors from PCM audio.
 * Allows unit testing verification logic with deterministic fixtures while running
 * sherpa-onnx 3D-Speaker CAM++ on-device in production.
 */
interface SpeakerEmbeddingProvider : Closeable {
    val modelId: String
    suspend fun extractEmbedding(samples: FloatArray, sampleRate: Int): FloatArray?
}

/**
 * On-device speaker embedding extractor backed by sherpa-onnx v2.0.3
 * using Alibaba 3D-Speaker CAM++ (`3dspeaker_speech_campplus_sv_en_voxceleb_16k.onnx`).
 */
class SherpaSpeakerEmbeddingProvider(
    private val modelFile: File,
    override val modelId: String = ModelDownloadManager.SPEAKER_EMBEDDING_MODEL_ID,
    private val numThreads: Int = 2
) : SpeakerEmbeddingProvider {

    companion object {
        const val MODEL_SAMPLE_RATE = 16000
    }

    private var extractor: SpeakerEmbeddingExtractor? = null
    private val lock = Any()

    private fun getOrCreateExtractor(): SpeakerEmbeddingExtractor {
        synchronized(lock) {
            extractor?.let { return it }
            require(modelFile.exists() && modelFile.length() > 1_000_000L) {
                "Speaker embedding model missing or incomplete: ${modelFile.absolutePath}"
            }
            AppLogger.i(
                "SpeakerEmbedding",
                "Loading sherpa-onnx SpeakerEmbeddingExtractor (${modelFile.name}, threads=$numThreads)"
            )
            val cfg = SpeakerEmbeddingExtractorConfig(
                model = modelFile.absolutePath,
                numThreads = numThreads,
                debug = false,
                provider = "cpu"
            )
            val created = SpeakerEmbeddingExtractor(assetManager = null, config = cfg)
            extractor = created
            AppLogger.i("SpeakerEmbedding", "SpeakerEmbeddingExtractor ready (dim=${created.dim()})")
            return created
        }
    }

    override suspend fun extractEmbedding(samples: FloatArray, sampleRate: Int): FloatArray? =
        withContext(Dispatchers.Default) {
            if (samples.isEmpty() || sampleRate <= 0) return@withContext null
            val pcm16k = if (sampleRate == MODEL_SAMPLE_RATE) {
                samples
            } else {
                AudioClipProcessor.resampleLinear(samples, sampleRate, MODEL_SAMPLE_RATE)
            }
            if (pcm16k.size < MODEL_SAMPLE_RATE) {
                return@withContext null
            }
            val ext = getOrCreateExtractor()
            val stream = ext.createStream()
            try {
                stream.acceptWaveform(pcm16k, MODEL_SAMPLE_RATE)
                stream.inputFinished()
                if (!ext.isReady(stream)) {
                    AppLogger.w("SpeakerEmbedding", "Stream not ready for ${pcm16k.size} samples")
                    return@withContext null
                }
                val raw = ext.compute(stream)
                if (raw.isEmpty()) return@withContext null
                SpeakerIdentityVerifier.l2Normalize(raw)
            } catch (t: Throwable) {
                AppLogger.e("SpeakerEmbedding", "Embedding extraction failed: ${t.message}", t)
                null
            } finally {
                try {
                    stream.release()
                } catch (_: Throwable) {
                }
            }
        }

    override fun close() {
        synchronized(lock) {
            try {
                extractor?.release()
            } catch (_: Throwable) {
            }
            extractor = null
        }
    }
}
