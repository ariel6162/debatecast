package com.debatecast.app.engine

import com.debatecast.app.data.AudioClipProcessor
import com.debatecast.app.data.DecodedAudio
import com.debatecast.app.model.DialogueTurn
import com.debatecast.app.model.Episode
import com.debatecast.app.model.EpisodeChapter
import com.debatecast.app.model.EpisodeChaptersCodec
import com.debatecast.app.model.EpisodeChaptersSidecar
import com.debatecast.app.model.HostScript
import com.debatecast.app.model.TurnType
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.security.MessageDigest
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.sin

/**
 * Per-turn voice synthesis callback (implemented by ZipVoice/PocketTTS on Android
 * or by a deterministic synthetic generator in JVM unit tests).
 */
fun interface TurnSynthesizer {
    suspend fun synthesizeTurn(
        speakerId: String,
        speakerName: String,
        text: String,
        turnType: TurnType
    ): DecodedAudio
}

/**
 * Pluggable audio file exporter (MediaCodec AAC M4A on Android; 16-bit PCM WAV in JVM tests).
 */
fun interface AudioFileExporter {
    fun export(targetFile: File, samples: FloatArray, sampleRate: Int): File
}

data class AssemblyConfig(
    val sampleRate: Int = AudioClipProcessor.TARGET_VOICE_SAMPLE_RATE,
    val targetLufs: Double = LoudnessNormalizer.TARGET_PODCAST_LUFS,
    val minTurnPauseMs: Int = 280,
    val maxTurnPauseMs: Int = 560,
    val directionExtraPauseMs: Int = 220,
    val quoteExtraPauseMs: Int = 140,
    val roomToneAmplitude: Float = 0.0012f,
    val includeIntroOutro: Boolean = true,
    val syntheticLabel: String = HostScript.LABEL,
    val introDisclosureText: String? = null,
    val outroDisclosureText: String? = null,
    val seed: Long = 0L,
    val voiceFingerprints: Map<String, String> = emptyMap()
)

data class AssembledEpisodeResult(
    val audioFile: File,
    val chaptersFile: File?,
    val chapters: EpisodeChaptersSidecar,
    val durationMs: Long,
    val timedTurns: List<DialogueTurn>,
    val loudnessLufs: Double,
    val loudnessBeforeLufs: Double,
    val peakLinear: Float,
    val cacheHits: Int,
    val cacheMisses: Int
)

interface AudioAssembler {
    suspend fun assembleEpisode(
        episode: Episode,
        outputAudioFile: File,
        chaptersOutputFile: File?,
        turnCacheDir: File?,
        config: AssemblyConfig,
        synthesizer: TurnSynthesizer,
        exporter: AudioFileExporter,
        onProgress: (completedSpoken: Int, totalSpoken: Int, detail: String) -> Unit = { _, _, _ -> }
    ): AssembledEpisodeResult
}

/**
 * Stage 3 Podcast Production Assembler & Mastering Engine:
 * - Per-turn synthesis with content-addressed disk cache & seamless resume on interruption
 * - Jittered inter-turn pauses (with subtle room tone bed, extra breath on directions/quotes)
 * - Studio intro & outro chime beds ducked underneath spoken AI-generated voices disclosure
 * - ITU-R BS.1770-4 K-weighted loudness normalization to -16 LUFS with -1.0 dBTP soft limiter
 * - M4A (MediaCodec AAC) / WAV export + Podcasting 2.0-compatible chapters sidecar JSON
 */
class EpisodeAudioAssembler : AudioAssembler {

    companion object {
        const val ANNOUNCER_SPEAKER_ID = "announcer"
        private const val TURN_TARGET_RMS = 0.14f
        private const val TURN_MAX_PEAK = 0.88f

        fun defaultIntroDisclosure(episode: Episode): String {
            val topicClean = episode.topic.trim().trimEnd('.', '!', '?')
            return if (topicClean.isNotBlank()) {
                "Welcome to DebateCast. This episode features AI-generated voices in an imagined conversation about $topicClean."
            } else {
                "Welcome to DebateCast. This episode features AI-generated voices in an imagined conversation."
            }
        }

        fun defaultOutroDisclosure(): String =
            "Thanks for listening to DebateCast. All voices in this episode were AI-generated."

        fun computeTurnCacheKey(
            episodeId: String,
            turnId: String,
            speakerId: String,
            turnType: TurnType,
            text: String,
            voiceFingerprint: String
        ): String {
            val payload = listOf(
                episodeId,
                turnId,
                speakerId,
                turnType.name,
                text.trim(),
                voiceFingerprint
            ).joinToString("|")
            val digest = MessageDigest.getInstance("SHA-256").digest(payload.toByteArray(Charsets.UTF_8))
            return digest.take(8).joinToString("") { "%02x".format(it) }
        }
    }

    override suspend fun assembleEpisode(
        episode: Episode,
        outputAudioFile: File,
        chaptersOutputFile: File?,
        turnCacheDir: File?,
        config: AssemblyConfig,
        synthesizer: TurnSynthesizer,
        exporter: AudioFileExporter,
        onProgress: (completedSpoken: Int, totalSpoken: Int, detail: String) -> Unit
    ): AssembledEpisodeResult {
        val sr = config.sampleRate
        val effectiveSeed = if (config.seed != 0L) config.seed else episode.id.hashCode().toLong()
        val rng = Random(effectiveSeed)
        turnCacheDir?.mkdirs()

        val activeCacheNames = HashSet<String>()
        var cacheHits = 0
        var cacheMisses = 0

        val spokenTurns = episode.turns.filter { it.isSpoken }
        val totalSpoken = spokenTurns.size
        val fallbackAnnouncerSpeakerId = spokenTurns.firstOrNull()?.speakerId ?: ANNOUNCER_SPEAKER_ID
        val fallbackAnnouncerName = spokenTurns.firstOrNull()?.speakerName ?: "Announcer"

        val timelineChunks = ArrayList<FloatArray>()
        var sampleCursor = 0L

        // 1. Intro stinger + spoken synthetic-voice disclosure
        var introEndMs = 0L
        if (config.includeIntroOutro) {
            currentCoroutineContext().ensureActive()
            onProgress(0, totalSpoken, "Preparing intro & AI-generated voices disclosure...")
            val introText = config.introDisclosureText?.takeIf { it.isNotBlank() }
                ?: defaultIntroDisclosure(episode)
            val (introVoice, hit) = loadOrSynthesizeSegment(
                cacheDir = turnCacheDir,
                cachePrefix = "intro",
                cacheKey = computeTurnCacheKey(
                    episodeId = episode.id,
                    turnId = "__intro__",
                    speakerId = ANNOUNCER_SPEAKER_ID,
                    turnType = TurnType.DIALOGUE,
                    text = introText,
                    voiceFingerprint = config.voiceFingerprints[ANNOUNCER_SPEAKER_ID].orEmpty()
                ),
                sampleRate = sr,
                activeCacheNames = activeCacheNames
            ) {
                trySynthesizeDisclosure(
                    synthesizer = synthesizer,
                    primarySpeakerId = ANNOUNCER_SPEAKER_ID,
                    fallbackSpeakerId = fallbackAnnouncerSpeakerId,
                    fallbackSpeakerName = fallbackAnnouncerName,
                    text = introText,
                    sampleRate = sr
                )
            }
            if (hit) cacheHits++ else cacheMisses++

            val introMixed = buildIntroSegment(introVoice, sr, config.roomToneAmplitude, rng)
            timelineChunks.add(introMixed)
            sampleCursor += introMixed.size
            introEndMs = samplesToMs(sampleCursor, sr)
        }

        // 2. Body turns (per-turn synthesis with cache/resume + jittered pauses + silent directions)
        val timedTurns = ArrayList<DialogueTurn>(episode.turns.size)
        var spokenDone = 0
        var pendingExtraPauseMs = 0
        var lastSpokenTurnType: TurnType? = null

        for (turn in episode.turns) {
            currentCoroutineContext().ensureActive()
            if (!turn.isSpoken) {
                // DIRECTION turns stay silent but add a natural beat before the next spoken turn
                val cueMs = samplesToMs(sampleCursor, sr)
                timedTurns.add(turn.copy(startMs = cueMs, endMs = cueMs))
                pendingExtraPauseMs = (pendingExtraPauseMs + config.directionExtraPauseMs).coerceAtMost(600)
                continue
            }

            if (spokenDone > 0) {
                val basePauseMs = jitterPauseMs(rng, config.minTurnPauseMs, config.maxTurnPauseMs)
                val quoteBoost = if (turn.type == TurnType.VERBATIM_QUOTE || lastSpokenTurnType == TurnType.VERBATIM_QUOTE) {
                    config.quoteExtraPauseMs
                } else {
                    0
                }
                val pauseMs = (basePauseMs + pendingExtraPauseMs + quoteBoost).coerceIn(180, 1400)
                val pausePcm = generateRoomTone(msToSamples(pauseMs, sr), config.roomToneAmplitude, rng)
                timelineChunks.add(pausePcm)
                sampleCursor += pausePcm.size
            }
            pendingExtraPauseMs = 0

            val cacheKey = computeTurnCacheKey(
                episodeId = episode.id,
                turnId = turn.id,
                speakerId = turn.speakerId,
                turnType = turn.type,
                text = turn.text,
                voiceFingerprint = config.voiceFingerprints[turn.speakerId].orEmpty()
            )
            val safeId = turn.id.replace(Regex("[^a-zA-Z0-9_-]"), "_").take(24)

            onProgress(spokenDone + 1, totalSpoken, "Voicing line ${spokenDone + 1} of $totalSpoken — ${turn.speakerName}")
            val (turnPcm, wasCacheHit) = loadOrSynthesizeSegment(
                cacheDir = turnCacheDir,
                cachePrefix = "turn_$safeId",
                cacheKey = cacheKey,
                sampleRate = sr,
                activeCacheNames = activeCacheNames
            ) {
                synthesizer.synthesizeTurn(turn.speakerId, turn.speakerName, turn.text, turn.type)
            }
            if (wasCacheHit) cacheHits++ else cacheMisses++

            val startMs = samplesToMs(sampleCursor, sr)
            if (turnPcm.isNotEmpty()) {
                timelineChunks.add(turnPcm)
                sampleCursor += turnPcm.size
            }
            val endMs = samplesToMs(sampleCursor, sr)
            timedTurns.add(turn.copy(startMs = startMs, endMs = endMs))

            lastSpokenTurnType = turn.type
            spokenDone++
        }

        // 3. Outro spoken synthetic-voice sign-off + closing studio tone
        var outroStartMs = samplesToMs(sampleCursor, sr)
        if (config.includeIntroOutro) {
            currentCoroutineContext().ensureActive()
            val preOutroPause = generateRoomTone(msToSamples(460, sr), config.roomToneAmplitude, rng)
            timelineChunks.add(preOutroPause)
            sampleCursor += preOutroPause.size
            outroStartMs = samplesToMs(sampleCursor, sr)

            onProgress(totalSpoken, totalSpoken, "Mastering outro & -16 LUFS loudness...")
            val outroText = config.outroDisclosureText?.takeIf { it.isNotBlank() }
                ?: defaultOutroDisclosure()
            val (outroVoice, hit) = loadOrSynthesizeSegment(
                cacheDir = turnCacheDir,
                cachePrefix = "outro",
                cacheKey = computeTurnCacheKey(
                    episodeId = episode.id,
                    turnId = "__outro__",
                    speakerId = ANNOUNCER_SPEAKER_ID,
                    turnType = TurnType.DIALOGUE,
                    text = outroText,
                    voiceFingerprint = config.voiceFingerprints[ANNOUNCER_SPEAKER_ID].orEmpty()
                ),
                sampleRate = sr,
                activeCacheNames = activeCacheNames
            ) {
                trySynthesizeDisclosure(
                    synthesizer = synthesizer,
                    primarySpeakerId = ANNOUNCER_SPEAKER_ID,
                    fallbackSpeakerId = fallbackAnnouncerSpeakerId,
                    fallbackSpeakerName = fallbackAnnouncerName,
                    text = outroText,
                    sampleRate = sr
                )
            }
            if (hit) cacheHits++ else cacheMisses++

            val outroMixed = buildOutroSegment(outroVoice, sr, config.roomToneAmplitude, rng)
            timelineChunks.add(outroMixed)
            sampleCursor += outroMixed.size
        }

        // 4. Concatenate master timeline
        val totalSamples = sampleCursor.toInt().coerceAtLeast(1)
        val masterPcm = FloatArray(totalSamples)
        var offset = 0
        for (chunk in timelineChunks) {
            val n = min(chunk.size, totalSamples - offset)
            if (n <= 0) break
            System.arraycopy(chunk, 0, masterPcm, offset, n)
            offset += n
        }

        // 5. Master bus ITU-R BS.1770-4 K-weighted loudness normalization to -16 LUFS
        val loudness = LoudnessNormalizer.normalizeToLufsInPlace(
            samples = masterPcm,
            sampleRate = sr,
            targetLufs = config.targetLufs
        )

        // 6. Export audio file (M4A via MediaCodec AAC on Android, WAV fallback / JVM test)
        val exportedFile = exporter.export(outputAudioFile, masterPcm, sr)
        val totalDurationMs = samplesToMs(masterPcm.size.toLong(), sr)

        // 7. Build & write chapters sidecar JSON
        val chaptersList = buildChapters(
            timedTurns = timedTurns,
            includeIntroOutro = config.includeIntroOutro,
            introEndMs = introEndMs,
            outroStartMs = outroStartMs,
            totalDurationMs = totalDurationMs
        )
        val chaptersSidecar = EpisodeChaptersSidecar(
            episodeId = episode.id,
            title = episode.title,
            syntheticLabel = config.syntheticLabel,
            durationMs = totalDurationMs,
            loudnessLufs = kotlin.math.round(loudness.measuredAfterLufs * 10.0) / 10.0,
            chapters = chaptersList
        )
        if (chaptersOutputFile != null) {
            EpisodeChaptersCodec.writeSidecar(chaptersOutputFile, chaptersSidecar)
        }

        // 8. Prune stale cache files from older script revisions (keeps current turns cached)
        if (turnCacheDir != null && turnCacheDir.isDirectory) {
            turnCacheDir.listFiles()?.forEach { f ->
                if (f.extension == "wav" && f.name !in activeCacheNames) {
                    f.delete()
                }
            }
        }

        return AssembledEpisodeResult(
            audioFile = exportedFile,
            chaptersFile = chaptersOutputFile,
            chapters = chaptersSidecar,
            durationMs = totalDurationMs,
            timedTurns = timedTurns,
            loudnessLufs = loudness.measuredAfterLufs,
            loudnessBeforeLufs = loudness.measuredBeforeLufs,
            peakLinear = loudness.peakLinear,
            cacheHits = cacheHits,
            cacheMisses = cacheMisses
        )
    }

    private suspend fun loadOrSynthesizeSegment(
        cacheDir: File?,
        cachePrefix: String,
        cacheKey: String,
        sampleRate: Int,
        activeCacheNames: MutableSet<String>,
        synthesize: suspend () -> DecodedAudio
    ): Pair<FloatArray, Boolean> {
        val fileName = "${cachePrefix}_${cacheKey}.wav"
        activeCacheNames.add(fileName)
        val cacheFile = cacheDir?.let { File(it, fileName) }

        if (cacheFile != null && cacheFile.isFile && cacheFile.length() > 44L) {
            try {
                val cached = AudioClipProcessor.readWav(cacheFile)
                if (cached.samples.isNotEmpty()) {
                    val resampled = AudioClipProcessor.resampleLinear(cached.samples, cached.sampleRate, sampleRate)
                    return resampled to true
                }
            } catch (_: Exception) {
                cacheFile.delete()
            }
        }

        val raw = synthesize()
        val prepared = prepareTurnPcm(raw, sampleRate)

        if (cacheFile != null && prepared.isNotEmpty()) {
            val tmp = File(cacheFile.parentFile, "${cacheFile.name}.tmp")
            AudioClipProcessor.writeWav16BitMono(tmp, prepared, sampleRate)
            if (!tmp.renameTo(cacheFile)) {
                AudioClipProcessor.writeWav16BitMono(cacheFile, prepared, sampleRate)
                tmp.delete()
            }
        }
        return prepared to false
    }

    private suspend fun trySynthesizeDisclosure(
        synthesizer: TurnSynthesizer,
        primarySpeakerId: String,
        fallbackSpeakerId: String,
        fallbackSpeakerName: String,
        text: String,
        sampleRate: Int
    ): DecodedAudio {
        val primary = try {
            synthesizer.synthesizeTurn(primarySpeakerId, "Announcer", text, TurnType.DIALOGUE)
        } catch (_: Exception) {
            DecodedAudio(FloatArray(0), sampleRate)
        }
        if (primary.samples.isNotEmpty()) return primary
        if (fallbackSpeakerId != primarySpeakerId) {
            val fallback = try {
                synthesizer.synthesizeTurn(fallbackSpeakerId, fallbackSpeakerName, text, TurnType.DIALOGUE)
            } catch (_: Exception) {
                DecodedAudio(FloatArray(0), sampleRate)
            }
            if (fallback.samples.isNotEmpty()) return fallback
        }
        return DecodedAudio(FloatArray(0), sampleRate)
    }

    private fun prepareTurnPcm(raw: DecodedAudio, targetSampleRate: Int): FloatArray {
        if (raw.samples.isEmpty()) return FloatArray(0)
        val resampled = AudioClipProcessor.resampleLinear(raw.samples, raw.sampleRate, targetSampleRate)
        AudioClipProcessor.removeDcOffsetInPlace(resampled)
        val trimmed = trimExcessSilence(resampled, targetSampleRate)
        AudioClipProcessor.normalizeSpeechInPlace(trimmed, targetRms = TURN_TARGET_RMS, maxPeak = TURN_MAX_PEAK)
        AudioClipProcessor.applyFadeInOutInPlace(trimmed, (targetSampleRate * 0.012f).toInt())
        return trimmed
    }

    private fun trimExcessSilence(samples: FloatArray, sampleRate: Int): FloatArray {
        val threshold = 0.008f
        val pad = (sampleRate * 0.055f).toInt()
        var start = 0
        while (start < samples.size && abs(samples[start]) < threshold) start++
        var end = samples.size - 1
        while (end > start && abs(samples[end]) < threshold) end--
        if (start >= end) return samples
        val s = (start - pad).coerceAtLeast(0)
        val e = (end + pad).coerceAtMost(samples.size)
        return if (e - s < sampleRate / 10) samples else samples.copyOfRange(s, e)
    }

    /**
     * Builds the intro segment: a warm studio chord stinger that plays cleanly for 1.1s,
     * smoothly ducks under the spoken "AI-generated voices" disclosure, and fades out.
     */
    private fun buildIntroSegment(
        spokenDisclosure: FloatArray,
        sampleRate: Int,
        roomToneAmp: Float,
        rng: Random
    ): FloatArray {
        val leadInSamples = msToSamples(950, sampleRate)
        val tailPadSamples = msToSamples(420, sampleRate)
        val totalSamples = if (spokenDisclosure.isNotEmpty()) {
            leadInSamples + spokenDisclosure.size + tailPadSamples
        } else {
            msToSamples(1800, sampleRate)
        }

        val out = generateRoomTone(totalSamples, roomToneAmp, rng)
        val musicEndSamples = min(totalSamples, leadInSamples + msToSamples(2200, sampleRate))
        val freqs = doubleArrayOf(261.63, 329.63, 392.00, 493.88, 587.33) // Cmaj9 studio motif

        for (i in 0 until musicEndSamples) {
            val t = i.toDouble() / sampleRate
            var tone = 0.0
            for ((idx, f) in freqs.withIndex()) {
                val noteStart = idx * 0.14
                if (t >= noteStart) {
                    val dt = t - noteStart
                    val noteEnv = (1.0 - exp(-dt * 28.0)) * exp(-dt * 1.65)
                    tone += (0.28 / (idx + 1.0)) * noteEnv *
                        (0.80 * sin(2.0 * PI * f * t) + 0.20 * sin(4.0 * PI * f * t))
                }
            }
            // Duck smoothly once spoken disclosure enters
            val duck = if (spokenDisclosure.isEmpty()) {
                1.0
            } else if (i < leadInSamples - msToSamples(180, sampleRate)) {
                1.0
            } else if (i < leadInSamples + msToSamples(120, sampleRate)) {
                val frac = (i - (leadInSamples - msToSamples(180, sampleRate))).toDouble() /
                    msToSamples(300, sampleRate).coerceAtLeast(1)
                1.0 - 0.80 * frac.coerceIn(0.0, 1.0)
            } else {
                0.20
            }
            val fadeOut = if (i > musicEndSamples - msToSamples(450, sampleRate)) {
                (musicEndSamples - i).toDouble() / msToSamples(450, sampleRate).coerceAtLeast(1)
            } else {
                1.0
            }
            out[i] += (tone * 0.26 * duck * fadeOut).toFloat()
        }

        for (i in spokenDisclosure.indices) {
            val dst = leadInSamples + i
            if (dst < out.size) {
                out[dst] += spokenDisclosure[i]
            }
        }
        AudioClipProcessor.applyFadeInOutInPlace(out, msToSamples(15, sampleRate))
        return out
    }

    /**
     * Builds the outro segment: spoken synthetic-voice sign-off followed by a gentle
     * studio closing chord that swells softly and fades to silence.
     */
    private fun buildOutroSegment(
        spokenSignOff: FloatArray,
        sampleRate: Int,
        roomToneAmp: Float,
        rng: Random
    ): FloatArray {
        val tailMusicSamples = msToSamples(1350, sampleRate)
        val totalSamples = spokenSignOff.size + tailMusicSamples
        val out = generateRoomTone(totalSamples, roomToneAmp, rng)

        for (i in spokenSignOff.indices) {
            out[i] += spokenSignOff[i]
        }

        val musicStart = (spokenSignOff.size - msToSamples(500, sampleRate)).coerceAtLeast(0)
        val freqs = doubleArrayOf(392.00, 329.63, 261.63, 523.25) // Warm G -> E -> C resolution
        for (i in musicStart until totalSamples) {
            val local = i - musicStart
            val t = local.toDouble() / sampleRate
            val musicLen = (totalSamples - musicStart).coerceAtLeast(1)
            val fadeIn = (local.toDouble() / msToSamples(350, sampleRate).coerceAtLeast(1)).coerceIn(0.0, 1.0)
            val fadeOut = ((musicLen - local).toDouble() / msToSamples(650, sampleRate).coerceAtLeast(1)).coerceIn(0.0, 1.0)
            val duck = if (i < spokenSignOff.size) 0.24 else 0.72
            var chord = 0.0
            for ((idx, f) in freqs.withIndex()) {
                val dt = (t - idx * 0.12).coerceAtLeast(0.0)
                if (t >= idx * 0.12) {
                    chord += 0.22 * exp(-dt * 1.15) * sin(2.0 * PI * f * t)
                }
            }
            out[i] += (chord * 0.24 * fadeIn * fadeOut * duck).toFloat()
        }

        AudioClipProcessor.applyFadeInOutInPlace(out, msToSamples(20, sampleRate))
        return out
    }

    private fun buildChapters(
        timedTurns: List<DialogueTurn>,
        includeIntroOutro: Boolean,
        introEndMs: Long,
        outroStartMs: Long,
        totalDurationMs: Long
    ): List<EpisodeChapter> {
        val chapters = ArrayList<EpisodeChapter>()
        if (includeIntroOutro && introEndMs > 0L) {
            chapters.add(
                EpisodeChapter(
                    startTimeSec = 0.0,
                    startMs = 0L,
                    endMs = introEndMs,
                    title = "Intro — AI-generated voices",
                    speakerName = "Announcer",
                    kind = "INTRO"
                )
            )
        }

        val spoken = timedTurns.filter { it.isSpoken }
        if (spoken.isNotEmpty()) {
            val sectionCount = when {
                spoken.size <= 4 -> 1
                spoken.size <= 10 -> 2
                else -> 3
            }
            val chunkSize = (spoken.size + sectionCount - 1) / sectionCount
            val sectionLabels = when (sectionCount) {
                1 -> listOf("Conversation")
                2 -> listOf("Opening & Context", "Deep Dive & Closing")
                else -> listOf("Opening", "Core Discussion", "Closing Takeaways")
            }

            for (secIdx in 0 until sectionCount) {
                val from = secIdx * chunkSize
                if (from >= spoken.size) break
                val to = min(spoken.size, from + chunkSize)
                val firstTurn = spoken[from]
                val lastTurn = spoken[to - 1]
                val hasQuote = spoken.subList(from, to).any { it.type == TurnType.VERBATIM_QUOTE }
                val baseTitle = sectionLabels.getOrElse(secIdx) { "Part ${secIdx + 1}" }
                val title = if (hasQuote) "$baseTitle (includes verbatim quote)" else baseTitle
                chapters.add(
                    EpisodeChapter(
                        startTimeSec = firstTurn.startMs / 1000.0,
                        startMs = firstTurn.startMs,
                        endMs = lastTurn.endMs,
                        title = title,
                        speakerName = firstTurn.speakerName,
                        kind = if (hasQuote) "QUOTE" else "SECTION"
                    )
                )
            }
        }

        if (includeIntroOutro && totalDurationMs > outroStartMs) {
            chapters.add(
                EpisodeChapter(
                    startTimeSec = outroStartMs / 1000.0,
                    startMs = outroStartMs,
                    endMs = totalDurationMs,
                    title = "Outro — AI-generated voices",
                    speakerName = "Announcer",
                    kind = "OUTRO"
                )
            )
        }
        return chapters
    }

    private fun jitterPauseMs(rng: Random, minMs: Int, maxMs: Int): Int {
        val lo = minMs.coerceAtLeast(80)
        val hi = maxMs.coerceAtLeast(lo)
        if (hi == lo) return lo
        return lo + rng.nextInt(hi - lo + 1)
    }

    /**
     * Generates low-level filtered studio room tone so pauses sound natural rather than digital dead silence.
     */
    private fun generateRoomTone(sampleCount: Int, amplitude: Float, rng: Random): FloatArray {
        if (sampleCount <= 0) return FloatArray(0)
        val out = FloatArray(sampleCount)
        if (amplitude <= 0f) return out
        var lp = 0f
        for (i in 0 until sampleCount) {
            val white = (rng.nextFloat() * 2f - 1f) * amplitude
            // Simple 1-pole low-pass to warm noise into gentle room tone
            lp = lp * 0.85f + white * 0.15f
            out[i] = lp
        }
        return out
    }

    private fun msToSamples(ms: Int, sampleRate: Int): Int =
        ((ms.toLong() * sampleRate) / 1000L).toInt().coerceAtLeast(0)

    private fun samplesToMs(samples: Long, sampleRate: Int): Long =
        if (sampleRate <= 0) 0L else (samples * 1000L) / sampleRate
}
