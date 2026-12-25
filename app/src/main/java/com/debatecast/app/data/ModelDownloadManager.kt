package com.debatecast.app.data

import android.content.Context
import android.content.SharedPreferences
import com.debatecast.app.model.LlmModelTier
import com.debatecast.app.model.ModelRuntimeStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit

class ModelDownloadManager(
    private val context: Context,
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()
) {
    companion object {
        // Primary high-fidelity voice cloning engine: ZipVoice Distill INT8 + Vocos 24kHz + English IPA lexicon (~162 MB total)
        const val ZIPVOICE_ARCHIVE_URL =
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/sherpa-onnx-zipvoice-distill-int8-zh-en-emilia.tar.bz2"
        const val ZIPVOICE_DIR_NAME = "sherpa-onnx-zipvoice-distill-int8-zh-en-emilia"
        const val VOCOS_24KHZ_URL =
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/vocoder-models/vocos_24khz.onnx"
        const val LEXICON_EN_US_URL =
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/lexicon-en-us.txt"

        val REQUIRED_ZIPVOICE_FILES = listOf(
            "tokens.txt",
            "encoder.int8.onnx",
            "decoder.int8.onnx",
            "vocos_24khz.onnx",
            "lexicon-en-us.txt"
        )

        // Optional lightweight fallback for custom unverified voices without transcripts
        const val POCKET_TTS_ARCHIVE_URL =
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/sherpa-onnx-pocket-tts-int8-2026-01-26.tar.bz2"
        const val POCKET_TTS_DIR_NAME = "sherpa-onnx-pocket-tts-int8-2026-01-26"

        val REQUIRED_POCKET_FILES = listOf(
            "lm_flow.int8.onnx",
            "lm_main.int8.onnx",
            "encoder.onnx",
            "decoder.int8.onnx",
            "text_conditioner.onnx",
            "vocab.json",
            "token_scores.json"
        )

        // Speaker identity verification model: Alibaba 3D-Speaker CAM++ trained on VoxCeleb (English, 16kHz, 28.23 MB)
        const val SPEAKER_EMBEDDING_MODEL_ID = "3dspeaker_speech_campplus_sv_en_voxceleb_16k"
        const val SPEAKER_EMBEDDING_FILE_NAME = "3dspeaker_speech_campplus_sv_en_voxceleb_16k.onnx"
        const val SPEAKER_EMBEDDING_URL =
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/speaker-recongition-models/3dspeaker_speech_campplus_sv_en_voxceleb_16k.onnx"
        const val SPEAKER_EMBEDDING_EXPECTED_BYTES = 29_596_979L

        private const val PREFS_NAME = "debatecast_models"
        private const val KEY_LLM_TIER = "llm_tier"
    }

    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val modelsRoot: File
        get() = File(context.filesDir, "models").apply { mkdirs() }

    private val _status = MutableStateFlow(computeStatus())
    val status: StateFlow<ModelRuntimeStatus> = _status.asStateFlow()

    fun selectedTier(): LlmModelTier {
        val saved = prefs.getString(KEY_LLM_TIER, LlmModelTier.GEMMA_4_E2B.id)
        return LlmModelTier.entries.firstOrNull { it.id == saved } ?: LlmModelTier.GEMMA_4_E2B
    }

    fun selectTier(tier: LlmModelTier) {
        prefs.edit().putString(KEY_LLM_TIER, tier.id).apply()
        refreshStatus()
    }

    fun getLlmModelFile(tier: LlmModelTier = selectedTier()): File =
        File(modelsRoot, tier.fileName)

    fun getZipVoiceDir(): File = File(modelsRoot, ZIPVOICE_DIR_NAME)

    fun getPocketTtsDir(): File = File(modelsRoot, POCKET_TTS_DIR_NAME)

    fun getSpeakerEmbeddingModelFile(): File =
        File(File(modelsRoot, "speaker_id"), SPEAKER_EMBEDDING_FILE_NAME)

    fun isSpeakerEmbeddingReady(): Boolean {
        val f = getSpeakerEmbeddingModelFile()
        return f.exists() && f.length() >= (SPEAKER_EMBEDDING_EXPECTED_BYTES * 0.98).toLong()
    }

    fun getDefaultHostReferenceWav(): File =
        File(getPocketTtsDir(), "test_wavs/bria.wav")

    fun isLlmReady(tier: LlmModelTier = selectedTier()): Boolean {
        val file = getLlmModelFile(tier)
        return file.exists() && file.length() >= (tier.expectedSizeBytes * 0.98).toLong()
    }

    fun isZipVoiceReady(): Boolean {
        val dir = getZipVoiceDir()
        if (!dir.isDirectory) return false
        return REQUIRED_ZIPVOICE_FILES.all { name ->
            val f = File(dir, name)
            f.exists() && f.length() > 100L
        }
    }

    fun isPocketTtsReady(): Boolean {
        val dir = getPocketTtsDir()
        if (!dir.isDirectory) return false
        return REQUIRED_POCKET_FILES.all { name ->
            val f = File(dir, name)
            f.exists() && f.length() > 100L
        }
    }

    fun isTtsReady(): Boolean = isZipVoiceReady()

    fun refreshStatus() {
        val current = _status.value
        val fresh = computeStatus()
        _status.value = fresh.copy(
            isDownloading = current.isDownloading,
            activeDownloadLabel = current.activeDownloadLabel,
            activeDownloadProgress = current.activeDownloadProgress,
            errorMessage = current.errorMessage
        )
    }

    private fun computeStatus(): ModelRuntimeStatus {
        val tier = selectedTier()
        val llmFile = getLlmModelFile(tier)
        val partFile = File(modelsRoot, "${tier.fileName}.part")
        val downloaded = when {
            llmFile.exists() -> llmFile.length()
            partFile.exists() -> partFile.length()
            else -> 0L
        }
        return ModelRuntimeStatus(
            llmTier = tier,
            llmReady = isLlmReady(tier),
            llmBytesDownloaded = downloaded,
            ttsReady = isTtsReady(),
            speakerEmbeddingReady = isSpeakerEmbeddingReady()
        )
    }

    suspend fun ensureAllModelsDownloaded(
        onNotificationProgress: (String, Float) -> Unit = { _, _ -> }
    ): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            _status.value = computeStatus().copy(
                isDownloading = true,
                activeDownloadLabel = "Checking local AI models...",
                activeDownloadProgress = 0f,
                errorMessage = null
            )

            val needTts = !isZipVoiceReady()
            val tier = selectedTier()
            val needLlm = !isLlmReady(tier)

            if (needTts) {
                val ttsWeight = if (needLlm) 0.20f else 1.0f
                downloadAndExtractZipVoice { label, p ->
                    val overall = p * ttsWeight
                    _status.value = _status.value.copy(
                        isDownloading = true,
                        activeDownloadLabel = label,
                        activeDownloadProgress = overall
                    )
                    onNotificationProgress(label, overall)
                }
            }

            if (needLlm) {
                val baseOffset = if (needTts) 0.20f else 0.0f
                val llmWeight = 1.0f - baseOffset
                downloadLlmResumable(tier) { label, p ->
                    val overall = baseOffset + p * llmWeight
                    _status.value = _status.value.copy(
                        isDownloading = true,
                        activeDownloadLabel = label,
                        activeDownloadProgress = overall,
                        llmBytesDownloaded = (p * tier.expectedSizeBytes).toLong()
                    )
                    onNotificationProgress(label, overall)
                }
            }

            _status.value = computeStatus().copy(
                isDownloading = false,
                activeDownloadLabel = "",
                activeDownloadProgress = 1f,
                errorMessage = null
            )
            Result.success(Unit)
        } catch (e: Exception) {
            _status.value = computeStatus().copy(
                isDownloading = false,
                errorMessage = e.message ?: "Model download failed"
            )
            Result.failure(e)
        }
    }

    suspend fun ensurePocketFallbackDownloaded(
        onProgress: (String, Float) -> Unit = { _, _ -> }
    ): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            if (!isPocketTtsReady()) {
                downloadAndExtractPocketTts(onProgress)
            }
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Downloads the 3D-Speaker CAM++ VoxCeleb ONNX model (28.23 MB) on first use for
     * cross-source speaker identity verification. Resumable & atomic.
     */
    suspend fun ensureSpeakerEmbeddingModelDownloaded(
        onProgress: (String, Float) -> Unit = { _, _ -> }
    ): Result<File> = withContext(Dispatchers.IO) {
        val target = getSpeakerEmbeddingModelFile()
        if (isSpeakerEmbeddingReady()) {
            return@withContext Result.success(target)
        }
        try {
            target.parentFile?.mkdirs()
            val partFile = File(target.parentFile, "${SPEAKER_EMBEDDING_FILE_NAME}.part")
            onProgress("Downloading Speaker Verification Model (28 MB)...", 0.05f)
            downloadFileResumable(
                url = SPEAKER_EMBEDDING_URL,
                partFile = partFile,
                expectedMinBytes = (SPEAKER_EMBEDDING_EXPECTED_BYTES * 0.98).toLong()
            ) { frac ->
                onProgress("Downloading Speaker ID Model (${(frac * 100).toInt()}%)...", frac)
            }
            moveAtomically(partFile, target)
            refreshStatus()
            onProgress("Speaker Verification Model ready", 1f)
            Result.success(target)
        } catch (e: Exception) {
            refreshStatus()
            Result.failure(e)
        }
    }

    private fun downloadAndExtractZipVoice(onProgress: (String, Float) -> Unit) {
        val dir = getZipVoiceDir()
        val hasCore = listOf("tokens.txt", "encoder.int8.onnx", "decoder.int8.onnx").all {
            val f = File(dir, it)
            f.exists() && f.length() > 100L
        }

        if (!hasCore) {
            val archiveFile = File(modelsRoot, "zipvoice-int8.tar.bz2.part")
            onProgress("Downloading High-Fidelity Voice Engine (104 MB)...", 0.02f)
            downloadFileResumable(
                url = ZIPVOICE_ARCHIVE_URL,
                partFile = archiveFile,
                expectedMinBytes = 100_000_000L
            ) { frac ->
                onProgress(
                    "Downloading Voice Engine (${(frac * 100).toInt()}%)...",
                    frac * 0.55f
                )
            }

            onProgress("Extracting Voice Engine...", 0.58f)
            extractTarBz2(archiveFile, modelsRoot)
            archiveFile.delete()
        }

        val vocoderFile = File(dir, "vocos_24khz.onnx")
        if (!vocoderFile.exists() || vocoderFile.length() < 45_000_000L) {
            val part = File(dir, "vocos_24khz.onnx.part")
            onProgress("Downloading 24kHz Vocos Vocoder (52 MB)...", 0.65f)
            downloadFileResumable(
                url = VOCOS_24KHZ_URL,
                partFile = part,
                expectedMinBytes = 50_000_000L
            ) { frac ->
                onProgress(
                    "Downloading Vocoder (${(frac * 100).toInt()}%)...",
                    0.65f + frac * 0.25f
                )
            }
            moveAtomically(part, vocoderFile)
        }

        val lexiconFile = File(dir, "lexicon-en-us.txt")
        if (!lexiconFile.exists() || lexiconFile.length() < 5_000_000L) {
            val part = File(dir, "lexicon-en-us.txt.part")
            onProgress("Downloading English Pronunciation Lexicon (6 MB)...", 0.92f)
            downloadFileResumable(
                url = LEXICON_EN_US_URL,
                partFile = part,
                expectedMinBytes = 5_500_000L
            ) { frac ->
                onProgress(
                    "Downloading English Lexicon (${(frac * 100).toInt()}%)...",
                    0.92f + frac * 0.07f
                )
            }
            moveAtomically(part, lexiconFile)
        }

        if (!isZipVoiceReady()) {
            val missing = REQUIRED_ZIPVOICE_FILES.filterNot {
                val f = File(dir, it)
                f.exists() && f.length() > 100L
            }
            throw IllegalStateException("ZipVoice setup finished but files are missing: $missing")
        }
        onProgress("High-Fidelity Voice Engine ready", 1f)
    }

    private fun downloadAndExtractPocketTts(onProgress: (String, Float) -> Unit) {
        val archiveFile = File(modelsRoot, "pocket-tts.tar.bz2.part")
        onProgress("Downloading Custom-Voice Fallback Engine (94 MB)...", 0.05f)
        downloadFileResumable(
            url = POCKET_TTS_ARCHIVE_URL,
            partFile = archiveFile,
            expectedMinBytes = 90_000_000L
        ) { frac ->
            onProgress("Downloading Fallback Voice Engine (${(frac * 100).toInt()}%)...", frac * 0.75f)
        }
        onProgress("Extracting Fallback Voice Engine...", 0.80f)
        extractTarBz2(archiveFile, modelsRoot)
        archiveFile.delete()
        if (!isPocketTtsReady()) {
            throw IllegalStateException("Pocket TTS extraction finished but required model files are missing")
        }
        onProgress("Fallback Voice Engine ready", 1f)
    }

    private fun extractTarBz2(archiveFile: File, destRoot: File) {
        val canonicalRoot = destRoot.canonicalPath
        FileInputStream(archiveFile).use { fis ->
            BufferedInputStream(fis, 65536).use { bis ->
                BZip2CompressorInputStream(bis).use { bzIn ->
                    TarArchiveInputStream(bzIn).use { tarIn ->
                        var entry = tarIn.nextEntry
                        while (entry != null) {
                            val outFile = File(destRoot, entry.name)
                            if (!outFile.canonicalPath.startsWith(canonicalRoot)) {
                                throw SecurityException("Unsafe archive entry: ${entry.name}")
                            }
                            if (entry.isDirectory) {
                                outFile.mkdirs()
                            } else {
                                outFile.parentFile?.mkdirs()
                                FileOutputStream(outFile).use { out ->
                                    tarIn.copyTo(out, 65536)
                                }
                            }
                            entry = tarIn.nextEntry
                        }
                    }
                }
            }
        }
    }

    private fun moveAtomically(partFile: File, finalFile: File) {
        if (finalFile.exists()) finalFile.delete()
        if (!partFile.renameTo(finalFile)) {
            partFile.copyTo(finalFile, overwrite = true)
            partFile.delete()
        }
    }

    private fun downloadLlmResumable(tier: LlmModelTier, onProgress: (String, Float) -> Unit) {
        val finalFile = getLlmModelFile(tier)
        val partFile = File(modelsRoot, "${tier.fileName}.part")
        downloadFileResumable(
            url = tier.downloadUrl,
            partFile = partFile,
            expectedMinBytes = (tier.expectedSizeBytes * 0.98).toLong()
        ) { frac ->
            val mbDone = (frac * tier.expectedSizeBytes / (1024 * 1024)).toInt()
            val mbTotal = (tier.expectedSizeBytes / (1024 * 1024)).toInt()
            onProgress("Downloading ${tier.displayName}: $mbDone / $mbTotal MB", frac)
        }
        moveAtomically(partFile, finalFile)
    }

    private fun downloadFileResumable(
        url: String,
        partFile: File,
        expectedMinBytes: Long,
        onProgress: (Float) -> Unit
    ) {
        partFile.parentFile?.mkdirs()
        val existingBytes = if (partFile.exists()) partFile.length() else 0L

        val reqBuilder = Request.Builder()
            .url(url)
            .header("User-Agent", "DebateCast-Android/1.1")
        if (existingBytes > 0L) {
            reqBuilder.header("Range", "bytes=$existingBytes-")
        }

        httpClient.newCall(reqBuilder.build()).execute().use { response ->
            if (!response.isSuccessful && response.code != 206 && response.code != 416) {
                throw IllegalStateException("Download failed with HTTP ${response.code} for $url")
            }
            if (response.code == 416 && existingBytes >= expectedMinBytes) {
                onProgress(1f)
                return
            }

            val isResume = response.code == 206
            val body = response.body ?: throw IllegalStateException("Empty download body")
            val contentLength = body.contentLength()
            val totalBytes = if (isResume && contentLength > 0) {
                existingBytes + contentLength
            } else if (contentLength > 0) {
                contentLength
            } else {
                expectedMinBytes
            }

            RandomAccessFile(partFile, "rw").use { raf ->
                if (isResume) {
                    raf.seek(existingBytes)
                } else {
                    raf.setLength(0L)
                }
                var written = if (isResume) existingBytes else 0L
                val buffer = ByteArray(65536)
                var lastEmit = 0L
                body.byteStream().use { input ->
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        raf.write(buffer, 0, read)
                        written += read
                        val now = System.currentTimeMillis()
                        if (now - lastEmit >= 200L) {
                            lastEmit = now
                            onProgress((written.toFloat() / totalBytes.coerceAtLeast(1L)).coerceIn(0f, 1f))
                        }
                    }
                }
                if (written < expectedMinBytes) {
                    throw IllegalStateException(
                        "Incomplete download: got $written bytes, expected at least $expectedMinBytes"
                    )
                }
                onProgress(1f)
            }
        }
    }

    fun computeModelStorageBytes(): Pair<Long, Long> {
        var llmBytes = 0L
        var voiceBytes = 0L
        modelsRoot.listFiles()?.forEach { f ->
            if (f.isFile && (f.name.endsWith(".litertlm") || f.name.endsWith(".litertlm.part"))) {
                llmBytes += f.length()
            } else {
                voiceBytes += folderSize(f)
            }
        }
        return llmBytes to voiceBytes
    }

    fun getFreeStorageBytes(): Long = try {
        context.filesDir.usableSpace
    } catch (_: Exception) {
        0L
    }

    private fun folderSize(file: File): Long {
        if (!file.exists()) return 0L
        if (file.isFile) return file.length()
        return file.listFiles()?.sumOf { folderSize(it) } ?: 0L
    }

    fun deleteAllModels() {
        modelsRoot.listFiles()?.forEach { it.deleteRecursively() }
        refreshStatus()
    }
}
