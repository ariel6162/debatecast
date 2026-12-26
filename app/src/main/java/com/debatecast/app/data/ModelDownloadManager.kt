package com.debatecast.app.data

import android.content.Context
import android.content.SharedPreferences
import com.debatecast.app.BuildConfig
import com.debatecast.app.model.LlmModelTier
import com.debatecast.app.model.ModelRuntimeStatus
import com.debatecast.app.util.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

sealed class DownloadCompletionDecision {
    data class Complete(val belowExpectedMinWarning: Boolean = false) : DownloadCompletionDecision()
    data class Resume(val reason: String) : DownloadCompletionDecision()
    data class Restart(val reason: String) : DownloadCompletionDecision()
    data class Fail(val reason: String) : DownloadCompletionDecision()
}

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

        private const val TAG = "ModelDownload"
        private const val PREFS_NAME = "debatecast_models"
        private const val KEY_LLM_TIER = "llm_tier"

        internal const val DEFAULT_MAX_ATTEMPTS = 5
        private const val BASE_BACKOFF_MS = 2_000L
        private const val MAX_BACKOFF_MS = 30_000L

        private val CONTENT_RANGE_TOTAL_REGEX = Regex("""(?i)^bytes\s+(?:\d+-\d+|\*)/(\d+)$""")
        private val CONTENT_RANGE_START_REGEX = Regex("""(?i)^bytes\s+(\d+)-\d+/(?:\d+|\*)$""")

        internal fun llmMinReadyBytes(expectedSizeBytes: Long): Long =
            (expectedSizeBytes * 99L) / 100L

        internal fun isLlmFileSizeValid(fileLength: Long, expectedSizeBytes: Long): Boolean =
            fileLength > 0L && (fileLength == expectedSizeBytes || fileLength >= llmMinReadyBytes(expectedSizeBytes))

        internal fun defaultBackoffMs(attempt: Int): Long {
            val shift = (attempt - 1).coerceIn(0, 10)
            return minOf(BASE_BACKOFF_MS shl shift, MAX_BACKOFF_MS)
        }

        internal fun parseContentRangeTotal(header: String?): Long? {
            val trimmed = header?.trim() ?: return null
            val match = CONTENT_RANGE_TOTAL_REGEX.matchEntire(trimmed) ?: return null
            return match.groupValues[1].toLongOrNull()?.takeIf { it > 0L }
        }

        internal fun parseContentRangeStart(header: String?): Long? {
            val trimmed = header?.trim() ?: return null
            val match = CONTENT_RANGE_START_REGEX.matchEntire(trimmed) ?: return null
            return match.groupValues[1].toLongOrNull()?.takeIf { it >= 0L }
        }

        internal fun extractXLinkedSizeHeader(response: Response): String? {
            var cur: Response? = response
            while (cur != null) {
                val raw = cur.header("X-Linked-Size")?.trim()
                if (!raw.isNullOrEmpty() && (raw.toLongOrNull() ?: 0L) > 0L) {
                    return raw
                }
                cur = cur.priorResponse
            }
            return null
        }

        internal fun resolveServerTotal(
            httpCode: Int,
            existingBytes: Long,
            contentLength: Long,
            contentRangeHeader: String?,
            xLinkedSizeHeader: String?
        ): Long? {
            val rangeTotal = parseContentRangeTotal(contentRangeHeader)
            val xLinkedSize = xLinkedSizeHeader?.trim()?.toLongOrNull()?.takeIf { it > 0L }
            val validContentLength = contentLength.takeIf { it > 0L }

            return when (httpCode) {
                416 -> rangeTotal ?: xLinkedSize
                206 -> rangeTotal
                    ?: validContentLength?.let { existingBytes.coerceAtLeast(0L) + it }
                    ?: xLinkedSize
                200 -> validContentLength ?: rangeTotal ?: xLinkedSize
                else -> rangeTotal ?: xLinkedSize
            }
        }

        internal fun computeProgressFraction(
            written: Long,
            serverTotal: Long?,
            fallbackTotal: Long
        ): Float {
            val total = when {
                serverTotal != null && serverTotal > 0L -> serverTotal
                fallbackTotal > 0L -> fallbackTotal
                else -> return 0f
            }
            return (written.toDouble() / total.toDouble()).toFloat().coerceIn(0f, 1f)
        }

        /**
         * Pure completion decision function for resumable downloads.
         *
         * Server-reported total (Content-Length / Content-Range total / X-Linked-Size) is authoritative
         * when known: matching it succeeds even if below [expectedMin] (with a warning flag).
         */
        internal fun evaluateDownloadCompletion(
            written: Long,
            serverTotal: Long?,
            expectedMin: Long,
            httpCode: Int
        ): DownloadCompletionDecision {
            val validServerTotal = serverTotal?.takeIf { it > 0L }

            return when (httpCode) {
                416 -> {
                    if (validServerTotal != null) {
                        when {
                            written == validServerTotal -> DownloadCompletionDecision.Complete(
                                belowExpectedMinWarning = written < expectedMin
                            )
                            written > validServerTotal -> DownloadCompletionDecision.Restart(
                                "Existing partial ($written bytes) exceeds server total ($validServerTotal bytes)"
                            )
                            else -> DownloadCompletionDecision.Restart(
                                "HTTP 416 with partial ($written bytes) smaller than server total ($validServerTotal bytes)"
                            )
                        }
                    } else {
                        if (written > 0L && written >= expectedMin) {
                            DownloadCompletionDecision.Complete(belowExpectedMinWarning = false)
                        } else {
                            DownloadCompletionDecision.Restart(
                                "HTTP 416 with unknown server total and partial ($written bytes) below expected minimum ($expectedMin bytes)"
                            )
                        }
                    }
                }

                200, 206 -> {
                    if (validServerTotal != null) {
                        when {
                            written == validServerTotal -> DownloadCompletionDecision.Complete(
                                belowExpectedMinWarning = written < expectedMin
                            )
                            written < validServerTotal -> DownloadCompletionDecision.Resume(
                                "Incomplete stream: got $written of $validServerTotal bytes"
                            )
                            else -> DownloadCompletionDecision.Restart(
                                "Downloaded size ($written bytes) exceeds server total ($validServerTotal bytes)"
                            )
                        }
                    } else {
                        when {
                            written > 0L && written >= expectedMin -> DownloadCompletionDecision.Complete(
                                belowExpectedMinWarning = false
                            )
                            written > 0L -> DownloadCompletionDecision.Resume(
                                "Incomplete download: got $written bytes, expected at least $expectedMin (server total unknown)"
                            )
                            else -> DownloadCompletionDecision.Fail(
                                "Empty download: got 0 bytes, expected at least $expectedMin"
                            )
                        }
                    }
                }

                408, 429, in 500..599 -> DownloadCompletionDecision.Resume(
                    "Transient HTTP $httpCode"
                )

                else -> DownloadCompletionDecision.Fail(
                    "Download failed with HTTP $httpCode"
                )
            }
        }

        internal fun moveAtomically(partFile: File, finalFile: File) {
            finalFile.parentFile?.mkdirs()
            if (finalFile.exists()) finalFile.delete()
            if (!partFile.renameTo(finalFile)) {
                partFile.copyTo(finalFile, overwrite = true)
                partFile.delete()
            }
        }

        /**
         * Promotes an already-complete `.part` file whose length equals [expectedExactBytes] to
         * [finalFile] without re-downloading. Returns true if promotion happened.
         */
        internal fun tryPromoteCompletePartFile(
            partFile: File,
            finalFile: File,
            expectedExactBytes: Long
        ): Boolean {
            if (expectedExactBytes <= 0L) return false
            if (finalFile.exists() && isLlmFileSizeValid(finalFile.length(), expectedExactBytes)) {
                return false
            }
            if (partFile.exists() && partFile.length() == expectedExactBytes) {
                moveAtomically(partFile, finalFile)
                return true
            }
            return false
        }

        private fun truncatePartFile(partFile: File) {
            if (!partFile.exists()) return
            if (!partFile.delete()) {
                RandomAccessFile(partFile, "rw").use { it.setLength(0L) }
            }
        }

        internal suspend fun downloadFileResumable(
            httpClient: OkHttpClient,
            url: String,
            partFile: File,
            expectedMinBytes: Long,
            expectedExactBytes: Long? = null,
            maxAttempts: Int = DEFAULT_MAX_ATTEMPTS,
            backoffDelayMs: (Int) -> Long = ::defaultBackoffMs,
            delayFn: suspend (Long) -> Unit = { delay(it) },
            userAgent: String = "DebateCast-Android/${BuildConfig.VERSION_NAME}",
            onProgress: (written: Long, total: Long, fraction: Float) -> Unit
        ) {
            require(maxAttempts >= 1) { "maxAttempts must be >= 1" }
            partFile.parentFile?.mkdirs()

            if (expectedExactBytes != null && expectedExactBytes > 0L &&
                partFile.exists() && partFile.length() == expectedExactBytes
            ) {
                AppLogger.i(
                    TAG,
                    "Partial file ${partFile.name} already matches exact expected size ($expectedExactBytes bytes); skipping download"
                )
                onProgress(expectedExactBytes, expectedExactBytes, 1f)
                return
            }

            var knownServerTotal: Long? = null
            var lastFailureReason = "Download failed"

            for (attempt in 1..maxAttempts) {
                currentCoroutineContext().ensureActive()
                val existingBytes = if (partFile.exists()) partFile.length() else 0L

                val previousKnownTotal = knownServerTotal
                if (previousKnownTotal != null && previousKnownTotal > 0L && existingBytes == previousKnownTotal) {
                    val decision = evaluateDownloadCompletion(
                        written = existingBytes,
                        serverTotal = previousKnownTotal,
                        expectedMin = expectedMinBytes,
                        httpCode = 200
                    )
                    if (decision is DownloadCompletionDecision.Complete) {
                        if (decision.belowExpectedMinWarning) {
                            AppLogger.w(
                                TAG,
                                "Partial ${partFile.name} ($existingBytes bytes) matches server total ($previousKnownTotal) below expectedMin=$expectedMinBytes"
                            )
                        }
                        onProgress(existingBytes, previousKnownTotal, 1f)
                        return
                    }
                }

                val reqBuilder = Request.Builder()
                    .url(url)
                    .header("User-Agent", userAgent)
                if (existingBytes > 0L) {
                    reqBuilder.header("Range", "bytes=$existingBytes-")
                }

                try {
                    httpClient.newCall(reqBuilder.build()).execute().use { response ->
                        val httpCode = response.code
                        val contentLength = response.header("Content-Length")?.trim()?.toLongOrNull()
                            ?: (response.body?.contentLength() ?: -1L)
                        val contentRangeHeader = response.header("Content-Range")
                        val xLinkedSizeHeader = extractXLinkedSizeHeader(response)
                        val reportedTotal = resolveServerTotal(
                            httpCode = httpCode,
                            existingBytes = existingBytes,
                            contentLength = contentLength,
                            contentRangeHeader = contentRangeHeader,
                            xLinkedSizeHeader = xLinkedSizeHeader
                        )
                        if (reportedTotal != null && reportedTotal > 0L) {
                            knownServerTotal = reportedTotal
                        }
                        val effectiveServerTotal = reportedTotal ?: knownServerTotal

                        if (httpCode != 200 && httpCode != 206) {
                            when (val decision = evaluateDownloadCompletion(
                                written = existingBytes,
                                serverTotal = effectiveServerTotal,
                                expectedMin = expectedMinBytes,
                                httpCode = httpCode
                            )) {
                                is DownloadCompletionDecision.Complete -> {
                                    if (decision.belowExpectedMinWarning) {
                                        AppLogger.w(
                                            TAG,
                                            "Download complete via HTTP $httpCode for ${partFile.name}: $existingBytes bytes matches server total ($effectiveServerTotal) below expectedMin=$expectedMinBytes"
                                        )
                                    }
                                    val total = effectiveServerTotal ?: existingBytes.coerceAtLeast(1L)
                                    onProgress(existingBytes, total, 1f)
                                    return
                                }
                                is DownloadCompletionDecision.Restart -> {
                                    AppLogger.w(
                                        TAG,
                                        "Restarting ${partFile.name} after HTTP $httpCode (attempt $attempt/$maxAttempts): ${decision.reason}"
                                    )
                                    truncatePartFile(partFile)
                                    lastFailureReason = decision.reason
                                }
                                is DownloadCompletionDecision.Resume -> {
                                    AppLogger.w(
                                        TAG,
                                        "Retrying ${partFile.name} after HTTP $httpCode (attempt $attempt/$maxAttempts): ${decision.reason}"
                                    )
                                    lastFailureReason = decision.reason
                                }
                                is DownloadCompletionDecision.Fail -> {
                                    throw IllegalStateException("${decision.reason} for $url")
                                }
                            }
                        } else {
                            // Never truncate an already-complete .part when server ignores Range and returns 200.
                            if (httpCode == 200 && existingBytes > 0L &&
                                effectiveServerTotal != null && existingBytes == effectiveServerTotal
                            ) {
                                val decision = evaluateDownloadCompletion(
                                    written = existingBytes,
                                    serverTotal = effectiveServerTotal,
                                    expectedMin = expectedMinBytes,
                                    httpCode = 200
                                )
                                if (decision is DownloadCompletionDecision.Complete) {
                                    if (decision.belowExpectedMinWarning) {
                                        AppLogger.w(
                                            TAG,
                                            "Existing partial ${partFile.name} ($existingBytes bytes) already matches server total ($effectiveServerTotal) below expectedMin=$expectedMinBytes; keeping without re-download"
                                        )
                                    } else {
                                        AppLogger.i(
                                            TAG,
                                            "Existing partial ${partFile.name} ($existingBytes bytes) already matches server total; keeping without re-download"
                                        )
                                    }
                                    onProgress(existingBytes, effectiveServerTotal, 1f)
                                    return
                                }
                            }

                            val rangeStart = if (httpCode == 206) parseContentRangeStart(contentRangeHeader) else null
                            if (httpCode == 206 && rangeStart != null && rangeStart != existingBytes) {
                                if (effectiveServerTotal != null && existingBytes == effectiveServerTotal) {
                                    onProgress(existingBytes, effectiveServerTotal, 1f)
                                    return
                                }
                                AppLogger.w(
                                    TAG,
                                    "Range start mismatch for ${partFile.name}: expected $existingBytes, server returned $rangeStart; restarting"
                                )
                                truncatePartFile(partFile)
                                lastFailureReason = "Range start mismatch: expected $existingBytes, got $rangeStart"
                            } else {
                                val body = response.body ?: throw IOException("Empty download body for $url")
                                val isResume = httpCode == 206
                                val fallbackTotal = expectedExactBytes ?: expectedMinBytes
                                val progressTotal = (effectiveServerTotal ?: fallbackTotal).coerceAtLeast(1L)
                                var written = if (isResume) existingBytes else 0L

                                RandomAccessFile(partFile, "rw").use { raf ->
                                    if (isResume) {
                                        raf.seek(existingBytes)
                                        if (existingBytes > 0L) {
                                            onProgress(
                                                existingBytes,
                                                progressTotal,
                                                computeProgressFraction(existingBytes, effectiveServerTotal, fallbackTotal)
                                            )
                                        }
                                    } else {
                                        raf.setLength(0L)
                                    }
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
                                                onProgress(
                                                    written,
                                                    progressTotal,
                                                    computeProgressFraction(written, effectiveServerTotal, fallbackTotal)
                                                )
                                            }
                                        }
                                    }
                                }

                                when (val decision = evaluateDownloadCompletion(
                                    written = written,
                                    serverTotal = effectiveServerTotal,
                                    expectedMin = expectedMinBytes,
                                    httpCode = httpCode
                                )) {
                                    is DownloadCompletionDecision.Complete -> {
                                        if (decision.belowExpectedMinWarning) {
                                            AppLogger.w(
                                                TAG,
                                                "Download complete for ${partFile.name}: written=$written matches serverTotal=$effectiveServerTotal (below expectedMin=$expectedMinBytes)"
                                            )
                                        }
                                        val finalTotal = effectiveServerTotal ?: written.coerceAtLeast(1L)
                                        onProgress(written, finalTotal, 1f)
                                        return
                                    }
                                    is DownloadCompletionDecision.Resume -> {
                                        AppLogger.w(
                                            TAG,
                                            "Download interrupted for ${partFile.name} (attempt $attempt/$maxAttempts): ${decision.reason}; keeping .part ($written bytes)"
                                        )
                                        lastFailureReason = decision.reason
                                    }
                                    is DownloadCompletionDecision.Restart -> {
                                        AppLogger.w(
                                            TAG,
                                            "Download size mismatch for ${partFile.name} (attempt $attempt/$maxAttempts): ${decision.reason}; truncating .part"
                                        )
                                        truncatePartFile(partFile)
                                        lastFailureReason = decision.reason
                                    }
                                    is DownloadCompletionDecision.Fail -> {
                                        throw IllegalStateException("${decision.reason} for $url")
                                    }
                                }
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: IOException) {
                    val currentLen = if (partFile.exists()) partFile.length() else 0L
                    val knownTotal = knownServerTotal
                    if (knownTotal != null && knownTotal > 0L && currentLen == knownTotal) {
                        val decision = evaluateDownloadCompletion(
                            written = currentLen,
                            serverTotal = knownTotal,
                            expectedMin = expectedMinBytes,
                            httpCode = 200
                        )
                        if (decision is DownloadCompletionDecision.Complete) {
                            if (decision.belowExpectedMinWarning) {
                                AppLogger.w(
                                    TAG,
                                    "Download reached server total ($knownTotal) before trailing I/O error on ${partFile.name} (below expectedMin=$expectedMinBytes)"
                                )
                            }
                            onProgress(currentLen, knownTotal, 1f)
                            return
                        }
                    }
                    lastFailureReason = "I/O error at $currentLen bytes: ${e.message ?: e.javaClass.simpleName}"
                    AppLogger.w(
                        TAG,
                        "Download I/O error for ${partFile.name} (attempt $attempt/$maxAttempts): $lastFailureReason",
                        e
                    )
                }

                if (attempt < maxAttempts) {
                    val waitMs = backoffDelayMs(attempt)
                    AppLogger.i(
                        TAG,
                        "Retrying ${partFile.name} in ${waitMs}ms (attempt ${attempt + 1}/$maxAttempts)"
                    )
                    delayFn(waitMs)
                }
            }

            throw IllegalStateException(
                "Incomplete download after $maxAttempts attempts: $lastFailureReason"
            )
        }
    }

    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val modelsRoot: File
        get() = File(context.filesDir, "models").apply { mkdirs() }

    private val activeDownloadFiles: MutableSet<String> =
        Collections.newSetFromMap(ConcurrentHashMap())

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

    private fun getLlmPartFile(tier: LlmModelTier = selectedTier()): File =
        File(modelsRoot, "${tier.fileName}.part")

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
        val partFile = getLlmPartFile(tier)
        if (!activeDownloadFiles.contains(partFile.absolutePath)) {
            if (tryPromoteCompletePartFile(partFile, file, tier.expectedSizeBytes)) {
                AppLogger.i(
                    TAG,
                    "Promoted complete partial ${partFile.name} (${file.length()} bytes) to ${file.name}"
                )
            }
        }
        return file.exists() && isLlmFileSizeValid(file.length(), tier.expectedSizeBytes)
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
        val llmReady = isLlmReady(tier)
        val llmFile = getLlmModelFile(tier)
        val partFile = getLlmPartFile(tier)
        val downloaded = when {
            llmFile.exists() -> llmFile.length()
            partFile.exists() -> partFile.length()
            else -> 0L
        }
        return ModelRuntimeStatus(
            llmTier = tier,
            llmReady = llmReady,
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
                downloadLlmResumable(tier) { label, p, bytesWritten ->
                    val overall = baseOffset + p * llmWeight
                    _status.value = _status.value.copy(
                        isDownloading = true,
                        activeDownloadLabel = label,
                        activeDownloadProgress = overall,
                        llmBytesDownloaded = bytesWritten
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
                expectedMinBytes = (SPEAKER_EMBEDDING_EXPECTED_BYTES * 0.98).toLong(),
                expectedExactBytes = SPEAKER_EMBEDDING_EXPECTED_BYTES
            ) { _, _, frac ->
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

    private suspend fun downloadAndExtractZipVoice(onProgress: (String, Float) -> Unit) {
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
            ) { _, _, frac ->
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
            ) { _, _, frac ->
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
            ) { _, _, frac ->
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

    private suspend fun downloadAndExtractPocketTts(onProgress: (String, Float) -> Unit) {
        val archiveFile = File(modelsRoot, "pocket-tts.tar.bz2.part")
        onProgress("Downloading Custom-Voice Fallback Engine (94 MB)...", 0.05f)
        downloadFileResumable(
            url = POCKET_TTS_ARCHIVE_URL,
            partFile = archiveFile,
            expectedMinBytes = 90_000_000L
        ) { _, _, frac ->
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

    private suspend fun downloadLlmResumable(
        tier: LlmModelTier,
        onProgress: (label: String, fraction: Float, bytesWritten: Long) -> Unit
    ) {
        val finalFile = getLlmModelFile(tier)
        val partFile = getLlmPartFile(tier)
        if (tryPromoteCompletePartFile(partFile, finalFile, tier.expectedSizeBytes)) {
            AppLogger.i(
                TAG,
                "Promoted complete partial ${partFile.name} (${finalFile.length()} bytes) to ${finalFile.name}"
            )
            onProgress("${tier.displayName} ready", 1f, finalFile.length())
            return
        }
        if (finalFile.exists() && isLlmFileSizeValid(finalFile.length(), tier.expectedSizeBytes)) {
            onProgress("${tier.displayName} ready", 1f, finalFile.length())
            return
        }
        downloadFileResumable(
            url = tier.downloadUrl,
            partFile = partFile,
            expectedMinBytes = llmMinReadyBytes(tier.expectedSizeBytes),
            expectedExactBytes = tier.expectedSizeBytes
        ) { written, total, frac ->
            val mbDone = (written / (1024L * 1024L)).toInt()
            val mbTotal = (total / (1024L * 1024L)).toInt().coerceAtLeast(1)
            onProgress("Downloading ${tier.displayName}: $mbDone / $mbTotal MB", frac, written)
        }
        moveAtomically(partFile, finalFile)
    }

    private suspend fun downloadFileResumable(
        url: String,
        partFile: File,
        expectedMinBytes: Long,
        expectedExactBytes: Long? = null,
        onProgress: (written: Long, total: Long, fraction: Float) -> Unit
    ) {
        val path = partFile.absolutePath
        activeDownloadFiles.add(path)
        try {
            Companion.downloadFileResumable(
                httpClient = httpClient,
                url = url,
                partFile = partFile,
                expectedMinBytes = expectedMinBytes,
                expectedExactBytes = expectedExactBytes,
                onProgress = onProgress
            )
        } finally {
            activeDownloadFiles.remove(path)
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
