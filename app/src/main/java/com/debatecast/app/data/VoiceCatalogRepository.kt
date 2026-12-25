package com.debatecast.app.data

import android.content.Context
import com.debatecast.app.model.VoiceCatalog
import com.debatecast.app.model.VoiceFigure
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

class VoiceCatalogRepository(
    private val context: Context,
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()
) {
    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
        encodeDefaults = true
    }

    private val voicesDir: File
        get() = File(context.filesDir, "voices").apply { mkdirs() }

    private val remoteCatalogFile: File
        get() = File(context.filesDir, "voice_catalog_remote.json")

    private val customFiguresFile: File
        get() = File(context.filesDir, "custom_voices.json")

    private val _catalogVersion = MutableStateFlow(1)
    val catalogVersion: StateFlow<Int> = _catalogVersion.asStateFlow()

    private val _figures = MutableStateFlow<List<VoiceFigure>>(emptyList())
    val figures: StateFlow<List<VoiceFigure>> = _figures.asStateFlow()

    init {
        reloadCatalog()
    }

    fun reloadCatalog() {
        val bundled = loadBundledCatalog()
        val remote = loadRemoteCatalog()
        val active = if (remote != null && remote.version >= bundled.version) remote else bundled
        val custom = loadCustomFigures()
        _catalogVersion.value = active.version
        val merged = (active.figures + custom).distinctBy { it.id }
        _figures.value = merged
    }

    private fun loadBundledCatalog(): VoiceCatalog {
        return try {
            val raw = context.assets.open("voice_catalog.json").bufferedReader().use { it.readText() }
            json.decodeFromString<VoiceCatalog>(raw)
        } catch (_: Exception) {
            VoiceCatalog(version = 1, figures = emptyList())
        }
    }

    private fun loadRemoteCatalog(): VoiceCatalog? {
        if (!remoteCatalogFile.exists()) return null
        return try {
            json.decodeFromString<VoiceCatalog>(remoteCatalogFile.readText())
        } catch (_: Exception) {
            null
        }
    }

    private fun loadCustomFigures(): List<VoiceFigure> {
        if (!customFiguresFile.exists()) return emptyList()
        return try {
            json.decodeFromString<List<VoiceFigure>>(customFiguresFile.readText())
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun saveRemoteCatalog(catalog: VoiceCatalog) {
        remoteCatalogFile.writeText(json.encodeToString(catalog))
        reloadCatalog()
    }

    fun addOrUpdateCustomFigure(figure: VoiceFigure) {
        val current = loadCustomFigures().filterNot { it.id == figure.id } + figure
        customFiguresFile.writeText(json.encodeToString(current))
        reloadCatalog()
    }

    /**
     * Registers a custom figure whose clean 24 kHz mono WAV clip is already prepared locally
     * (e.g. from Stage 1 HostCreationPipeline), avoiding redundant network downloads during voicing.
     */
    fun installLocalCachedVoice(figure: VoiceFigure, localWavFile: File) {
        if (localWavFile.exists() && localWavFile.length() > 44_000L) {
            val dest = getCachedVoiceWav(figure.id)
            dest.parentFile?.mkdirs()
            localWavFile.copyTo(dest, overwrite = true)
        }
        addOrUpdateCustomFigure(figure)
    }

    fun removeCustomFigure(figureId: String) {
        val current = loadCustomFigures().filterNot { it.id == figureId }
        customFiguresFile.writeText(json.encodeToString(current))
        getCachedVoiceWav(figureId).delete()
        reloadCatalog()
    }

    fun getFigureById(id: String): VoiceFigure? = _figures.value.firstOrNull { it.id == id }

    fun getCachedVoiceWav(figureId: String): File =
        File(voicesDir, "${figureId}_v${_catalogVersion.value}.wav")

    fun isVoiceCached(figureId: String): Boolean {
        val f = getCachedVoiceWav(figureId)
        return f.exists() && f.length() > 44_000L
    }

    fun clearCachedVoice(figureId: String) {
        voicesDir.listFiles { f -> f.name.startsWith("${figureId}_v") || f.name == "$figureId.wav" }
            ?.forEach { it.delete() }
    }

    /**
     * Ensures a clean, 24 kHz mono normalized reference WAV is cached locally for [figure].
     * Uses HTTP Range requests when byteStart/byteEnd are specified (~300 KB download).
     * For verified catalog voices with a transcript, preserves the exact [trimStartSec, trimEndSec]
     * PCM window so ZipVoice prompt audio and referenceText stay sample-aligned.
     */
    suspend fun ensureVoiceReference(
        figure: VoiceFigure,
        onStatus: (String) -> Unit = {}
    ): Result<File> = withContext(Dispatchers.IO) {
        val cachedWav = getCachedVoiceWav(figure.id)
        if (cachedWav.exists() && cachedWav.length() > 44_000L) {
            return@withContext Result.success(cachedWav)
        }

        val tempRaw = File(context.cacheDir, "raw_${figure.id}.audio")
        try {
            onStatus("Downloading clean voice sample for ${figure.displayName}...")
            downloadAudioSlice(figure, tempRaw)

            onStatus("Preparing voice profile for ${figure.displayName}...")
            val useExactZipVoiceWindow = figure.verified &&
                figure.sampleTranscript.isNotBlank() &&
                figure.trimEndSec > figure.trimStartSec + 1.5f

            val prepared = if (useExactZipVoiceWindow) {
                if (figure.byteEnd > figure.byteStart) {
                    // Decode from 0s of the HTTP byte slice and slice exact PCM to avoid MP3 seek drift
                    val decoded = AudioClipProcessor.decodeAudioFile(
                        file = tempRaw,
                        trimStartSec = 0f,
                        maxDurationSec = figure.trimEndSec + 1.5f
                    )
                    if (decoded.samples.size < decoded.sampleRate * 2) {
                        throw IllegalStateException("Voice sample for ${figure.displayName} was too short")
                    }
                    val exact = AudioClipProcessor.sliceSamples(decoded, figure.trimStartSec, figure.trimEndSec)
                    AudioClipProcessor.prepareExactVoiceReference(exact)
                } else {
                    val dur = (figure.trimEndSec - figure.trimStartSec).coerceIn(3f, 12f)
                    val decoded = AudioClipProcessor.decodeAudioFile(
                        file = tempRaw,
                        trimStartSec = figure.trimStartSec,
                        maxDurationSec = dur
                    )
                    if (decoded.samples.size < decoded.sampleRate * 2) {
                        throw IllegalStateException("Voice sample for ${figure.displayName} was too short")
                    }
                    AudioClipProcessor.prepareExactVoiceReference(decoded)
                }
            } else {
                val trimStart = if (figure.byteEnd > figure.byteStart) 0f else figure.trimStartSec
                val maxDur = if (figure.trimEndSec > figure.trimStartSec) {
                    (figure.trimEndSec - figure.trimStartSec).coerceIn(8f, 22f)
                } else {
                    16f
                }
                val decoded = AudioClipProcessor.decodeAudioFile(
                    file = tempRaw,
                    trimStartSec = trimStart,
                    maxDurationSec = maxDur + 4f
                )
                if (decoded.samples.size < decoded.sampleRate * 3) {
                    throw IllegalStateException("Voice sample for ${figure.displayName} was too short")
                }
                AudioClipProcessor.prepareVoiceReference(
                    input = decoded,
                    targetDurationSec = 12f,
                    autoSelectBestWindow = !figure.verified
                )
            }

            AudioClipProcessor.writeWav16BitMono(cachedWav, prepared.samples, prepared.sampleRate)
            Result.success(cachedWav)
        } catch (e: Exception) {
            cachedWav.delete()
            Result.failure(e)
        } finally {
            tempRaw.delete()
        }
    }

    private fun downloadAudioSlice(figure: VoiceFigure, outFile: File) {
        val reqBuilder = Request.Builder()
            .url(figure.audioUrl)
            .header("User-Agent", "DebateCast-Android/1.0")

        val useRange = figure.byteEnd > figure.byteStart
        if (useRange) {
            reqBuilder.header("Range", "bytes=${figure.byteStart}-${figure.byteEnd}")
        }

        httpClient.newCall(reqBuilder.build()).execute().use { response ->
            if (!response.isSuccessful && response.code != 206) {
                throw IllegalStateException("Audio download failed (HTTP ${response.code}) for ${figure.displayName}")
            }
            val body = response.body ?: throw IllegalStateException("Empty audio response")
            val maxBytes = if (useRange) (figure.byteEnd - figure.byteStart + 65536L) else 4_500_000L
            FileOutputStream(outFile).use { fos ->
                val buf = ByteArray(32768)
                var total = 0L
                body.byteStream().use { input ->
                    while (total < maxBytes) {
                        val read = input.read(buf)
                        if (read == -1) break
                        fos.write(buf, 0, read)
                        total += read
                    }
                }
            }
        }
        if (!outFile.exists() || outFile.length() < 16_000L) {
            throw IllegalStateException("Downloaded voice sample is empty for ${figure.displayName}")
        }
        if (useRange && figure.audioUrl.lowercase().contains(".mp3")) {
            alignToFirstMp3FrameSync(outFile)
        }
    }

    /**
     * Mid-file HTTP byte ranges can start inside a partial MP3 frame.
     * Aligns the slice to the first valid MPEG Layer III frame header (0xFF 0xE0+)
     * so Android's MediaExtractor always recognizes and decodes the stream cleanly.
     */
    private fun alignToFirstMp3FrameSync(file: File) {
        val bytes = file.readBytes()
        if (bytes.size < 4096) return
        // Already starts with ID3 or MPEG sync
        if ((bytes[0] == 'I'.code.toByte() && bytes[1] == 'D'.code.toByte() && bytes[2] == '3'.code.toByte())) {
            return
        }
        val limit = minOf(bytes.size - 4, 8192)
        for (i in 0 until limit) {
            val b0 = bytes[i].toInt() and 0xFF
            val b1 = bytes[i + 1].toInt() and 0xFF
            val b2 = bytes[i + 2].toInt() and 0xFF
            val isSync = b0 == 0xFF && (b1 and 0xE0) == 0xE0
            val layer = (b1 shr 1) and 0x03
            val bitrateIdx = (b2 shr 4) and 0x0F
            val sampleRateIdx = (b2 shr 2) and 0x03
            if (isSync && layer == 1 && bitrateIdx in 1..14 && sampleRateIdx != 3) {
                if (i > 0) {
                    FileOutputStream(file).use { it.write(bytes, i, bytes.size - i) }
                }
                return
            }
        }
    }

    fun loadVoiceSamples(figureId: String): DecodedAudio {
        val wav = getCachedVoiceWav(figureId)
        require(wav.exists()) { "Voice reference not cached for $figureId" }
        return AudioClipProcessor.readWav(wav)
    }
}
