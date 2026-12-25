package com.debatecast.app

import com.debatecast.app.data.AudioClipProcessor
import com.debatecast.app.data.DecodedAudio
import com.debatecast.app.data.HostRepository
import com.debatecast.app.data.RssFeedParser
import com.debatecast.app.engine.AssemblyConfig
import com.debatecast.app.engine.AudioFileExporter
import com.debatecast.app.engine.EpisodeAudioAssembler
import com.debatecast.app.engine.LoudnessNormalizer
import com.debatecast.app.engine.TurnSynthesizer
import com.debatecast.app.model.DialogueTurn
import com.debatecast.app.model.Episode
import com.debatecast.app.model.EpisodeChaptersCodec
import com.debatecast.app.model.HostProfile
import com.debatecast.app.model.HostScript
import com.debatecast.app.model.HostVerificationStatus
import com.debatecast.app.model.SampleSourceKind
import com.debatecast.app.model.TurnType
import com.debatecast.app.model.VerifiedReferenceClip
import com.debatecast.app.model.VoiceProvenance
import com.debatecast.app.update.UpdateManifestParser
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class Stage3AssemblyUnitTests {

    private val wavExporter = AudioFileExporter { targetFile, samples, sampleRate ->
        val wavFile = if (targetFile.extension.equals("wav", ignoreCase = true)) {
            targetFile
        } else {
            File(targetFile.parentFile, targetFile.nameWithoutExtension + ".wav")
        }
        AudioClipProcessor.writeWav16BitMono(wavFile, samples, sampleRate)
        wavFile
    }

    @Test
    fun `end to end fixture hosts and fixture script assemble wav with sane duration loudness chapters and synthetic label`() = runBlocking {
        val tempRoot = Files.createTempDirectory("debatecast_stage3_e2e").toFile()
        try {
            val sr = 24000
            val hostRepo = HostRepository(File(tempRoot, "hosts"))
            val alice = createFixtureHost(hostRepo, "Q100", "Alice Mercer", 185.0, sr)
            val ben = createFixtureHost(hostRepo, "Q200", "Ben Rivera", 125.0, sr)
            assertNotNull(hostRepo.getHost("Q100"))
            assertNotNull(hostRepo.getHost("Q200"))

            val turns = listOf(
                DialogueTurn(
                    id = "t1",
                    speakerId = alice.id,
                    speakerName = alice.displayName,
                    text = "Modern battery storage is reshaping how regional grids absorb midday solar peaks across the country.",
                    sourceIds = listOf("S1"),
                    type = TurnType.DIALOGUE
                ),
                DialogueTurn(
                    id = "t2",
                    speakerId = ben.id,
                    speakerName = ben.displayName,
                    text = "That shift only works when transmission lines keep pace with utility-scale lithium and iron-air installations.",
                    sourceIds = listOf("S2"),
                    type = TurnType.DIALOGUE
                ),
                DialogueTurn(
                    id = "d1",
                    speakerId = "",
                    speakerName = "Direction",
                    text = "Brief reflective pause before quoting the report.",
                    type = TurnType.DIRECTION
                ),
                DialogueTurn(
                    id = "t3",
                    speakerId = alice.id,
                    speakerName = alice.displayName,
                    text = "Grid-scale storage deployments doubled year over year in major interconnects.",
                    sourceIds = listOf("S1"),
                    type = TurnType.VERBATIM_QUOTE
                ),
                DialogueTurn(
                    id = "t4",
                    speakerId = ben.id,
                    speakerName = ben.displayName,
                    text = "And lower curtailment costs directly reduce evening peak wholesale prices for everyday households.",
                    sourceIds = listOf("S2"),
                    type = TurnType.DIALOGUE
                )
            )

            val episode = Episode(
                id = "ep_stage3_e2e",
                title = "Grid Storage & Renewables",
                topic = "Grid-scale battery storage",
                createdAtMs = 1_700_000_000_000L,
                speakerIds = listOf(alice.id, ben.id),
                speakerNames = listOf(alice.displayName, ben.displayName),
                includeHost = false,
                turns = turns,
                hostScript = HostScript(HostScript.LABEL, emptyList())
            )

            val outWav = File(tempRoot, "episodes/${episode.id}.wav")
            val chaptersFile = File(tempRoot, "episodes/${episode.id}.chapters.json")
            val cacheDir = File(tempRoot, "episodes/turn_cache/${episode.id}")

            val assembler = EpisodeAudioAssembler()
            val result = assembler.assembleEpisode(
                episode = episode,
                outputAudioFile = outWav,
                chaptersOutputFile = chaptersFile,
                turnCacheDir = cacheDir,
                config = AssemblyConfig(
                    sampleRate = sr,
                    targetLufs = -16.0,
                    syntheticLabel = episode.effectiveSyntheticLabel,
                    seed = 2026L
                ),
                synthesizer = syntheticSpeechEngine(sr),
                exporter = wavExporter
            )

            // 1. Assembled audio file exists and decodes cleanly
            assertTrue("Assembled WAV must exist", result.audioFile.isFile)
            assertTrue("Assembled WAV must be non-trivial size", result.audioFile.length() > 100_000L)
            val decoded = AudioClipProcessor.readWav(result.audioFile)
            assertEquals(sr, decoded.sampleRate)

            // 2. Duration is sane and matches decoded WAV length
            val wavDurationMs = (decoded.samples.size.toLong() * 1000L) / decoded.sampleRate
            assertTrue(
                "Reported duration (${result.durationMs}ms) should match WAV ($wavDurationMs ms)",
                abs(result.durationMs - wavDurationMs) <= 50L
            )
            assertTrue(
                "Assembled duration should be sane (> 10s, < 90s), got ${result.durationMs}ms",
                result.durationMs in 10_000L..90_000L
            )

            // 3. K-weighted loudness is normalized to -16 LUFS without digital clipping
            val measuredOnDiskLufs = LoudnessNormalizer.measureIntegratedLufs(decoded.samples, decoded.sampleRate)
            assertTrue(
                "Assembled WAV loudness should be near -16.0 LUFS (±1.5 LU), got $measuredOnDiskLufs",
                measuredOnDiskLufs in -17.5..-14.5
            )
            val peak = decoded.samples.maxOf { abs(it) }
            assertTrue("Peak amplitude must stay <= 0.92 (no clipping), got $peak", peak <= 0.92f)

            // 4. Spoken turn timestamps strictly monotonic after intro; DIRECTION stays silent
            val timedSpoken = result.timedTurns.filter { it.isSpoken }
            assertEquals(4, timedSpoken.size)
            assertTrue("First spoken turn must start after intro (>1000ms), got ${timedSpoken[0].startMs}", timedSpoken[0].startMs > 1000L)
            for (i in timedSpoken.indices) {
                assertTrue("Turn $i must have positive duration", timedSpoken[i].endMs > timedSpoken[i].startMs)
                if (i > 0) {
                    assertTrue(
                        "Turn $i must start after previous turn ended",
                        timedSpoken[i].startMs > timedSpoken[i - 1].endMs
                    )
                }
            }
            val timedDirection = result.timedTurns.first { !it.isSpoken }
            assertEquals("DIRECTION turn must remain silent", timedDirection.startMs, timedDirection.endMs)

            // 5. Chapters sidecar JSON exists, decodes cleanly, and carries synthetic disclosure
            assertTrue("Chapters sidecar JSON must exist", chaptersFile.isFile)
            val sidecar = EpisodeChaptersCodec.readSidecar(chaptersFile)
            assertNotNull(sidecar)
            assertEquals(HostScript.LABEL, sidecar!!.syntheticLabel)
            assertEquals(episode.id, sidecar.episodeId)
            assertTrue("Expected at least intro + body + outro chapters", sidecar.chapters.size >= 3)
            assertEquals("INTRO", sidecar.chapters.first().kind)
            assertTrue(sidecar.chapters.first().title.contains("AI-generated voices", ignoreCase = true))
            assertEquals("OUTRO", sidecar.chapters.last().kind)
            assertTrue(sidecar.chapters.last().title.contains("AI-generated voices", ignoreCase = true))
            assertTrue("All initial segments should be cache misses", result.cacheHits == 0 && result.cacheMisses == 6)
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun `turn cache resumes interrupted assembly and only resynthesizes edited turns`() = runBlocking {
        val tempRoot = Files.createTempDirectory("debatecast_stage3_cache").toFile()
        try {
            val sr = 24000
            val turns = listOf(
                DialogueTurn("t1", "Q1", "Alice", "First line about orbital mechanics and launches.", type = TurnType.DIALOGUE),
                DialogueTurn("t2", "Q2", "Ben", "Second line comparing reusable boosters and cost.", type = TurnType.DIALOGUE),
                DialogueTurn("t3", "Q1", "Alice", "Third line discussing deep space logistics.", type = TurnType.DIALOGUE)
            )
            val episode = Episode(
                id = "ep_cache_resume",
                title = "Orbital Launch",
                topic = "Reusable rockets",
                createdAtMs = 1L,
                speakerIds = listOf("Q1", "Q2"),
                speakerNames = listOf("Alice", "Ben"),
                includeHost = false,
                turns = turns,
                hostScript = HostScript(HostScript.LABEL, emptyList())
            )
            val outWav = File(tempRoot, "ep_cache_resume.wav")
            val chaptersFile = File(tempRoot, "ep_cache_resume.chapters.json")
            val cacheDir = File(tempRoot, "turn_cache")
            val assembler = EpisodeAudioAssembler()
            val baseSynth = syntheticSpeechEngine(sr)

            // Run 1: Fail deliberately on turn 3 (after intro, t1, t2 are cached)
            val synthesizedRun1 = mutableListOf<String>()
            var failedAsExpected = false
            try {
                assembler.assembleEpisode(
                    episode = episode,
                    outputAudioFile = outWav,
                    chaptersOutputFile = chaptersFile,
                    turnCacheDir = cacheDir,
                    config = AssemblyConfig(sampleRate = sr, seed = 99L),
                    synthesizer = TurnSynthesizer { spkId, spkName, text, type ->
                        if (text.contains("Third line")) {
                            throw IllegalStateException("Simulated crash on turn 3")
                        }
                        synthesizedRun1.add(text)
                        baseSynth.synthesizeTurn(spkId, spkName, text, type)
                    },
                    exporter = wavExporter
                )
            } catch (e: IllegalStateException) {
                failedAsExpected = e.message?.contains("Simulated crash") == true
            }
            assertTrue("Run 1 must fail at turn 3", failedAsExpected)
            assertEquals("Intro + 2 turns should have been synthesized before crash", 3, synthesizedRun1.size)

            // Run 2: Resume — intro, t1, t2 must come from cache; only t3 and outro synthesized
            val synthesizedRun2 = mutableListOf<String>()
            val resumed = assembler.assembleEpisode(
                episode = episode,
                outputAudioFile = outWav,
                chaptersOutputFile = chaptersFile,
                turnCacheDir = cacheDir,
                config = AssemblyConfig(sampleRate = sr, seed = 99L),
                synthesizer = TurnSynthesizer { spkId, spkName, text, type ->
                    synthesizedRun2.add(text)
                    baseSynth.synthesizeTurn(spkId, spkName, text, type)
                },
                exporter = wavExporter
            )
            assertEquals("Resume should hit cache for intro + t1 + t2", 3, resumed.cacheHits)
            assertEquals("Resume should only synthesize t3 + outro", 2, resumed.cacheMisses)
            assertEquals(2, synthesizedRun2.size)
            assertTrue(outWav.isFile)

            // Run 3: Edit ONLY turn 2 -> only turn 2 should be re-synthesized; other 4 segments cached
            val edited = episode.copy(
                turns = episode.turns.map { t ->
                    if (t.id == "t2") t.copy(text = "Updated second line about methane engines and turnaround time.") else t
                }
            )
            val synthesizedRun3 = mutableListOf<String>()
            val afterEdit = assembler.assembleEpisode(
                episode = edited,
                outputAudioFile = outWav,
                chaptersOutputFile = chaptersFile,
                turnCacheDir = cacheDir,
                config = AssemblyConfig(sampleRate = sr, seed = 99L),
                synthesizer = TurnSynthesizer { spkId, spkName, text, type ->
                    synthesizedRun3.add(text)
                    baseSynth.synthesizeTurn(spkId, spkName, text, type)
                },
                exporter = wavExporter
            )
            assertEquals("All unchanged segments (intro, t1, t3, outro) must hit cache", 4, afterEdit.cacheHits)
            assertEquals("Only edited turn 2 should miss cache", 1, afterEdit.cacheMisses)
            assertEquals(listOf("Updated second line about methane engines and turnaround time."), synthesizedRun3)
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun `jittered pauses vary deterministically across turns`() = runBlocking {
        val tempRoot = Files.createTempDirectory("debatecast_stage3_jitter").toFile()
        try {
            val sr = 24000
            val turns = List(7) { idx ->
                DialogueTurn(
                    id = "t$idx",
                    speakerId = if (idx % 2 == 0) "Q1" else "Q2",
                    speakerName = if (idx % 2 == 0) "Alice" else "Ben",
                    text = "Turn number $idx with steady conversational phrasing.",
                    type = TurnType.DIALOGUE
                )
            }
            val episode = Episode(
                id = "ep_jitter",
                title = "Jitter Test",
                topic = "Timing",
                createdAtMs = 1L,
                speakerIds = listOf("Q1", "Q2"),
                speakerNames = listOf("Alice", "Ben"),
                includeHost = false,
                turns = turns
            )
            val assembler = EpisodeAudioAssembler()
            val cfg = AssemblyConfig(
                sampleRate = sr,
                minTurnPauseMs = 280,
                maxTurnPauseMs = 560,
                includeIntroOutro = false,
                seed = 123456L
            )
            val runA = assembler.assembleEpisode(
                episode = episode,
                outputAudioFile = File(tempRoot, "a.wav"),
                chaptersOutputFile = null,
                turnCacheDir = null,
                config = cfg,
                synthesizer = syntheticSpeechEngine(sr),
                exporter = wavExporter
            )
            val runB = assembler.assembleEpisode(
                episode = episode,
                outputAudioFile = File(tempRoot, "b.wav"),
                chaptersOutputFile = null,
                turnCacheDir = null,
                config = cfg,
                synthesizer = syntheticSpeechEngine(sr),
                exporter = wavExporter
            )

            val gapsA = (0 until runA.timedTurns.lastIndex).map { i ->
                runA.timedTurns[i + 1].startMs - runA.timedTurns[i].endMs
            }
            val gapsB = (0 until runB.timedTurns.lastIndex).map { i ->
                runB.timedTurns[i + 1].startMs - runB.timedTurns[i].endMs
            }
            assertEquals("Same seed must produce deterministic jitter", gapsA, gapsB)
            assertTrue("All gaps must stay within [275, 565] ms, got $gapsA", gapsA.all { it in 275L..565L })
            assertTrue("Jittered pauses should not all be identical, got $gapsA", gapsA.distinct().size >= 3)
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun `k weighted loudness normalizer hits minus 16 lufs on quiet and loud audio without clipping`() {
        for (sr in listOf(24000, 48000)) {
            val quiet = synthesizeSpeechWave(sr, durationSec = 4.0, f0Hz = 165.0, amplitude = 0.03f)
            val loud = synthesizeSpeechWave(sr, durationSec = 4.0, f0Hz = 165.0, amplitude = 0.65f)

            val quietRes = LoudnessNormalizer.normalizeToLufsInPlace(quiet, sr, targetLufs = -16.0)
            val loudRes = LoudnessNormalizer.normalizeToLufsInPlace(loud, sr, targetLufs = -16.0)

            assertTrue(
                "Quiet audio @ $sr Hz should normalize near -16 LUFS, got ${quietRes.measuredAfterLufs}",
                quietRes.measuredAfterLufs in -17.0..-15.0
            )
            assertTrue(
                "Loud audio @ $sr Hz should normalize near -16 LUFS, got ${loudRes.measuredAfterLufs}",
                loudRes.measuredAfterLufs in -17.0..-15.0
            )
            assertTrue("Quiet normalized peak must stay <= 0.90, got ${quietRes.peakLinear}", quietRes.peakLinear <= 0.90f)
            assertTrue("Loud normalized peak must stay <= 0.90, got ${loudRes.peakLinear}", loudRes.peakLinear <= 0.90f)
        }
    }

    @Test
    fun `update manifest parser handles debatecast downloads schema and version 2_0_0 code 7 comparisons`() {
        assertEquals(
            "https://raw.githubusercontent.com/ariel6162/debatecast-downloads/main/update-manifest.json",
            UpdateManifestParser.DEFAULT_MANIFEST_URL
        )

        val newerJson = """
            {
              "versionName": "2.1.0",
              "versionCode": 8,
              "apkUrl": "https://github.com/ariel6162/debatecast-downloads/releases/download/v2.1.0/debatecast-2.1.0.apk",
              "releaseNotes": "Improved mastering and new hosts."
            }
        """.trimIndent()
        val newer = UpdateManifestParser.parseManifestJson(newerJson)
        assertNotNull(newer)
        val evalNewer = UpdateManifestParser.evaluateUpdate(newer!!, currentVersionName = "2.0.0", currentVersionCode = 7)
        assertTrue(evalNewer.hasAppUpdate)
        assertEquals("2.1.0", evalNewer.latestVersion)
        assertEquals(8, evalNewer.latestVersionCode)

        val sameEval = UpdateManifestParser.evaluateUpdate(
            newer.copy(versionName = "2.0.0", versionCode = 7),
            currentVersionName = "2.0.0",
            currentVersionCode = 7
        )
        assertFalse("Same version 2.0.0/code 7 must not prompt update", sameEval.hasAppUpdate)

        val olderEval = UpdateManifestParser.evaluateUpdate(
            newer.copy(versionName = "1.2.0", versionCode = 6),
            currentVersionName = "2.0.0",
            currentVersionCode = 7
        )
        assertFalse("Older version 1.2.0/code 6 must not prompt update", olderEval.hasAppUpdate)

        // Nested schema + alternate field names
        val nestedJson = """
            {
              "latest": {
                "version": "v2.0.1",
                "code": "8",
                "download_url": "https://example.com/debatecast-2.0.1.apk",
                "changelog": "Hotfix release"
              }
            }
        """.trimIndent()
        val nested = UpdateManifestParser.parseManifestJson(nestedJson)
        assertNotNull(nested)
        val evalNested = UpdateManifestParser.evaluateUpdate(nested!!, currentVersionName = "2.0.0", currentVersionCode = 7)
        assertTrue(evalNested.hasAppUpdate)
        assertEquals("2.0.1", evalNested.latestVersion)
        assertEquals("Hotfix release", evalNested.releaseNotes)

        // Reject insecure non-HTTPS APK URL and malformed JSON
        val insecure = UpdateManifestParser.evaluateUpdate(
            newer.copy(apkUrl = "http://insecure.example.com/app.apk"),
            currentVersionName = "2.0.0",
            currentVersionCode = 7
        )
        assertFalse("HTTP APK URL must be rejected", insecure.hasAppUpdate)
        assertNull(UpdateManifestParser.parseManifestJson("not-json"))
    }

    @Test
    fun `rss parser rejects video enclosures in malformed xml fallback mode too`() {
        // Deliberately unclosed tag forces regex fallback parser
        val brokenXml = """
            <rss version="2.0"><channel><title>Broken Feed</title>
            <item><title>Video Episode</title><enclosure url="https://cdn.example.com/v.mp4" type="video/mp4" /></item>
            <item><title>Audio Episode</title><enclosure url="https://cdn.example.com/a.m4a" type="audio/mp4" /></item>
            <item><title>Unclosed
        """.trimIndent()
        val parsed = RssFeedParser.parseRssXml(brokenXml, "https://example.com/broken.xml")
        assertEquals(1, parsed.episodes.size)
        assertEquals("https://cdn.example.com/a.m4a", parsed.episodes.first().audioUrl)
    }

    private fun createFixtureHost(
        repo: HostRepository,
        qid: String,
        name: String,
        f0Hz: Double,
        sampleRate: Int
    ): HostProfile {
        val clipFile = File(repo.getHostClipsDir(qid), "ref_1.wav")
        val refSamples = synthesizeSpeechWave(sampleRate, durationSec = 2.0, f0Hz = f0Hz, amplitude = 0.25f)
        AudioClipProcessor.writeWav16BitMono(clipFile, refSamples, sampleRate)
        val prov = VoiceProvenance(
            sourceId = "fixture:$qid",
            sourceKind = SampleSourceKind.LOCAL_FILE,
            sourceTitle = "Fixture Clip $name",
            sourceUrl = "https://example.org/$qid.wav",
            clipStartSec = 0f,
            clipEndSec = 2f,
            snrDb = 28f
        )
        val profile = HostProfile(
            id = qid,
            displayName = name,
            normalizedName = name.lowercase().replace(' ', '_'),
            wikidataQid = qid,
            verificationStatus = HostVerificationStatus.VERIFIED_AUTO,
            verificationConfidence = 0.95f,
            referenceClips = listOf(
                VerifiedReferenceClip(
                    clipId = "ref_1",
                    wavPath = clipFile.absolutePath,
                    durationSec = 2.0f,
                    sampleTranscript = "Sample fixture reference clip.",
                    provenance = prov
                )
            ),
            provenance = listOf(prov)
        )
        repo.saveHost(profile)
        return profile
    }

    private fun syntheticSpeechEngine(sampleRate: Int): TurnSynthesizer =
        TurnSynthesizer { speakerId, _, text, _ ->
            val words = text.trim().split(Regex("\\s+")).count { it.isNotBlank() }.coerceAtLeast(3)
            val durationSec = (words * 0.28).coerceIn(1.2, 8.0)
            val (f0, amp) = when (speakerId) {
                "Q100", "Q1" -> 195.0 to 0.09f // quieter voice to test leveling
                "Q200", "Q2" -> 128.0 to 0.36f // louder voice to test leveling
                else -> 155.0 to 0.20f         // announcer voice
            }
            DecodedAudio(
                samples = synthesizeSpeechWave(sampleRate, durationSec, f0, amp),
                sampleRate = sampleRate
            )
        }

    private fun synthesizeSpeechWave(
        sampleRate: Int,
        durationSec: Double,
        f0Hz: Double,
        amplitude: Float
    ): FloatArray {
        val count = (sampleRate * durationSec).toInt().coerceAtLeast(1)
        val out = FloatArray(count)
        for (i in 0 until count) {
            val t = i.toDouble() / sampleRate
            val syllableEnv = 0.40 + 0.60 * abs(sin(PI * 3.2 * t))
            val harmonic = 0.55 * sin(2.0 * PI * f0Hz * t) +
                0.28 * sin(2.0 * PI * f0Hz * 2.0 * t) +
                0.17 * sin(2.0 * PI * f0Hz * 3.0 * t)
            out[i] = (amplitude * syllableEnv * harmonic).toFloat().coerceIn(-0.98f, 0.98f)
        }
        return out
    }
}
