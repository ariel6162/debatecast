package com.debatecast.app

import com.debatecast.app.data.AudioClipProcessor
import com.debatecast.app.data.SourceResearchService
import com.debatecast.app.engine.PocketTtsVoiceEngine
import com.debatecast.app.engine.ScriptGroundingParser
import com.debatecast.app.model.GroundingStatus
import com.debatecast.app.model.SourceFact
import com.debatecast.app.model.VoiceCatalog
import com.debatecast.app.model.VoiceFigure
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class DebateCastUnitTests {

    private val sampleSpeakers = listOf(
        VoiceFigure(
            id = "barack_obama",
            displayName = "Barack Obama",
            category = "Politics",
            audioUrl = "https://example.com/obama.mp3"
        ),
        VoiceFigure(
            id = "mrbeast",
            displayName = "MrBeast",
            category = "Creators",
            audioUrl = "https://example.com/mrbeast.mp3"
        ),
        VoiceFigure(
            id = "benjamin_netanyahu",
            displayName = "Benjamin Netanyahu",
            category = "Politics",
            audioUrl = "https://example.com/netanyahu.mp3"
        )
    )

    private val sampleSources = listOf(
        SourceFact(
            id = "S1",
            speakerId = "barack_obama",
            speakerName = "Barack Obama",
            sourceType = "Wikipedia",
            title = "Barack Obama",
            url = "https://en.wikipedia.org/wiki/Barack_Obama",
            excerpt = "Barack Obama emphasized strengthening democratic institutions, expanding healthcare access, and investing in education and clean energy."
        ),
        SourceFact(
            id = "S2",
            speakerId = "mrbeast",
            speakerName = "MrBeast",
            sourceType = "Wikipedia",
            title = "MrBeast",
            url = "https://en.wikipedia.org/wiki/MrBeast",
            excerpt = "Jimmy Donaldson, known online as MrBeast, is known for fast-paced philanthropic YouTube videos, large-scale challenges, and reinvesting revenue into production."
        )
    )

    @Test
    fun `script parser verifies valid citations and strips markdown brackets`() {
        val raw = """
            ```json
            {
              "title": "Policy vs Philanthropy",
              "turns": [
                {
                  "speaker": "Host",
                  "text": "Welcome to DebateCast. Today Barack Obama and MrBeast discuss solving big problems.",
                  "sourceIds": []
                },
                {
                  "speaker": "Barack Obama",
                  "text": "Strengthening democratic institutions and investing in education and healthcare access creates lasting change [S1].",
                  "sourceIds": ["S1", "S999"]
                },
                {
                  "speaker": "MrBeast",
                  "text": "Reinvesting revenue into large-scale philanthropic challenges lets creators fund immediate real-world help.",
                  "sourceIds": ["S2"]
                }
              ]
            }
            ```
        """.trimIndent()

        val (title, turns) = ScriptGroundingParser.parseAndVerify(
            rawModelOutput = raw,
            topic = "Philanthropy vs Policy",
            speakers = sampleSpeakers,
            sources = sampleSources,
            includeHost = true
        )

        assertEquals("Policy vs Philanthropy", title)
        assertEquals(3, turns.size)
        assertEquals(GroundingStatus.HOST_TRANSITION, turns[0].groundingStatus)

        // Hallucinated S999 must be stripped, leaving only S1
        assertEquals(listOf("S1"), turns[1].sourceIds)
        assertEquals(GroundingStatus.VERIFIED, turns[1].groundingStatus)
        assertFalse(turns[1].text.contains("[S1]"))

        assertEquals(listOf("S2"), turns[2].sourceIds)
        assertEquals(GroundingStatus.VERIFIED, turns[2].groundingStatus)
    }

    @Test
    fun `audio clip processor wav roundtrip and normalization`() {
        val sr = 24000
        val samples = FloatArray(sr) { i ->
            0.05f * sin(2.0 * PI * 440.0 * i / sr).toFloat() + 0.02f // includes DC offset
        }
        AudioClipProcessor.removeDcOffsetInPlace(samples)
        val meanAfter = samples.average()
        assertTrue("DC offset should be near zero, got $meanAfter", abs(meanAfter) < 1e-4)

        AudioClipProcessor.normalizeSpeechInPlace(samples)
        val peak = samples.maxOf { abs(it) }
        assertTrue("Normalized peak should be healthy (0.15..0.98), got $peak", peak in 0.15f..0.98f)

        val tmp = File.createTempFile("debatecast_test_", ".wav")
        try {
            AudioClipProcessor.writeWav16BitMono(tmp, samples, sr)
            val decoded = AudioClipProcessor.readWav(tmp)
            assertEquals(sr, decoded.sampleRate)
            assertEquals(samples.size, decoded.samples.size)
        } finally {
            tmp.delete()
        }
    }

    @Test
    fun `audio clip processor selects speech window over silence`() {
        val sr = 1000
        val total = FloatArray(sr * 10)
        // First 4 seconds silent, seconds 5..8 active sine speech, last 2 silent
        for (i in sr * 4 until sr * 8) {
            total[i] = 0.25f * sin(2.0 * PI * 180.0 * i / sr).toFloat()
        }
        val selected = AudioClipProcessor.selectCleanestSpeechWindow(total, sr, sr * 3)
        val rms = kotlin.math.sqrt(selected.map { it * it }.average())
        assertTrue("Selected window should contain the active speech segment (rms=$rms)", rms > 0.10)
    }

    @Test
    fun `pocket tts sentence chunker keeps turns concise`() {
        val engine = PocketTtsVoiceEngine()
        val longTurn = "First sentence establishes the main point clearly. " +
            "Second sentence adds concrete historical context from the verified record. " +
            "Third sentence responds directly to the opposing argument with clarity. " +
            "Fourth sentence wraps up the point cleanly for listeners."
        val chunks = engine.splitIntoNaturalChunks(longTurn)
        assertTrue(chunks.size >= 2)
        assertTrue(chunks.all { it.length <= 220 })
    }

    @Test
    fun `source research keyword extraction filters stop words`() {
        val service = SourceResearchService()
        val kws = service.extractKeywords("Should AI replace human creativity in the future?")
        assertTrue("creativity" in kws)
        assertTrue("human" in kws)
        assertTrue("replace" in kws)
        assertFalse("should" in kws)
        assertFalse("the" in kws)
    }

    // Unit-test working directory differs between standalone JUnit (app module)
    // and Gradle/CI (may be repo root); resolve assets from either.
    private fun assetFile(name: String): File {
        val candidates = listOf(
            File("src/main/assets/$name"),
            File("app/src/main/assets/$name")
        )
        return candidates.firstOrNull { it.exists() } ?: candidates.first()
    }

    @Test
    fun `bundled verified voice catalog parses cleanly with required headline figures`() {
        val catalogFile = assetFile("voice_catalog.json")
        assertTrue("voice_catalog.json must exist at ${catalogFile.absolutePath}", catalogFile.exists())
        val catalog = Json { ignoreUnknownKeys = true }.decodeFromString<VoiceCatalog>(catalogFile.readText())
        assertTrue("Catalog version must be >= 2 for ZipVoice transcripts", catalog.version >= 2)
        assertTrue("Catalog must have at least 20 verified figures", catalog.figures.size >= 20)
        val ids = catalog.figures.map { it.id }.toSet()
        assertTrue("barack_obama" in ids)
        assertTrue("mrbeast" in ids)
        assertTrue("benjamin_netanyahu" in ids)
        assertTrue(catalog.figures.all { it.audioUrl.startsWith("https://") && it.verified })
        assertTrue(
            "Every verified figure must have a non-empty ZipVoice reference transcript",
            catalog.figures.all { it.sampleTranscript.isNotBlank() && it.trimEndSec > it.trimStartSec }
        )
        assertTrue("host_ref.wav asset must exist", assetFile("host_ref.wav").length() > 44_000L)
        assertTrue(
            "debatecast_lexicon_extra.txt asset must exist",
            assetFile("debatecast_lexicon_extra.txt").length() > 1000L
        )
    }

    @Test
    fun `script parser strips gemma thinking tags and recovers truncated json turns`() {
        val truncatedWithThinking = """
            <|thought|>Let me plan the turns carefully using S1 and S2.<|thought|>
            {"title":"Building Scale vs Public Policy","turns":[
              {"speaker":"Barack Obama","text":"Strengthening democratic institutions and expanding healthcare access matters.","sourceIds":["S1"]},
              {"speaker":"MrBeast","text":"Reinvesting revenue into large-scale philanthropic challenges funds immediate help.","sourceIds":["S2"]},
              {"speaker":"Barack Obama","text":"This last turn got cut off mid-sentence
        """.trimIndent()

        val (title, turns) = ScriptGroundingParser.parseAndVerify(
            rawModelOutput = truncatedWithThinking,
            topic = "Philanthropy vs Policy",
            speakers = sampleSpeakers,
            sources = sampleSources,
            includeHost = false
        )

        assertEquals("Building Scale vs Public Policy", title)
        assertEquals(2, turns.size)
        assertEquals("Barack Obama", turns[0].speakerName)
        assertEquals("MrBeast", turns[1].speakerName)
        assertEquals(GroundingStatus.VERIFIED, turns[0].groundingStatus)
        assertEquals(GroundingStatus.VERIFIED, turns[1].groundingStatus)
    }

    @Test
    fun `pocket tts engine filenames match downloader required files exactly`() {
        assertEquals(
            com.debatecast.app.data.ModelDownloadManager.REQUIRED_POCKET_FILES.toSet(),
            PocketTtsVoiceEngine.EXPECTED_FILES.toSet()
        )
    }

    @Test
    fun `zipvoice engine filenames match downloader required files exactly`() {
        assertEquals(
            com.debatecast.app.data.ModelDownloadManager.REQUIRED_ZIPVOICE_FILES.toSet(),
            com.debatecast.app.engine.VoiceCloningEngine.EXPECTED_ZIPVOICE_FILES.toSet()
        )
    }

    @Test
    fun `tts text normalizer converts years currencies percentages ordinals and abbreviations`() {
        val input = "In 2026, the U.S. spent $4.5 billion — up 12% since the 44th president Dr. Smith spoke in 1998."
        val norm = com.debatecast.app.engine.TtsTextNormalizer.normalizeForSpeech(input)
        assertTrue(norm.contains("twenty twenty six"))
        assertTrue(norm.contains("United States"))
        assertTrue(norm.contains("four point five billion dollars"))
        assertTrue(norm.contains("twelve percent"))
        assertTrue(norm.contains("forty fourth"))
        assertTrue(norm.contains("Doctor"))
        assertTrue(norm.contains("nineteen ninety eight"))
    }

    @Test
    fun `english ipa tokenizer inserts space tokens between words and handles possessives and oov`() {
        val sampleLex = mapOf(
            "security" to listOf("s", "ᵻ", "k", "j", "ˈ", "ʊ", "ɹ", "ᵻ", "ɾ", "i"),
            "iran" to listOf("ɪ", "ɹ", "ˈ", "ɑ", "ː", "n"),
            "policy" to listOf("p", "ˈ", "ɑ", "ː", "l", "ɪ", "s", "i")
        )
        val valid = setOf(" ", ".", ",", "s", "ᵻ", "k", "j", "ˈ", "ʊ", "ɹ", "ɾ", "i", "ɪ", "ɑ", "ː", "n", "p", "l", "z", "æ", "b", "t")
        val tokenizer = com.debatecast.app.engine.EnglishIpaTokenizer(sampleLex, valid)
        val tokens = tokenizer.tokenize("Iran's security policy.")
        assertTrue("Must emit space tokens between English words", tokens.count { it == " " } == 2)
        assertTrue("Must keep trailing punctuation", tokens.last() == ".")
        // Iran's -> iran + z
        assertEquals("z", tokens[tokens.indexOf(" ") - 1])
    }

    @Test
    fun `episode transcript share formatter includes timestamps citations and source links`() {
        val ep = com.debatecast.app.model.Episode(
            id = "ep_test",
            title = "Policy vs Philanthropy",
            topic = "Solving Big Problems",
            createdAtMs = 1L,
            speakerIds = listOf("barack_obama", "mrbeast"),
            speakerNames = listOf("Barack Obama", "MrBeast"),
            sources = sampleSources,
            turns = listOf(
                com.debatecast.app.model.DialogueTurn(
                    id = "t1",
                    speakerId = "barack_obama",
                    speakerName = "Barack Obama",
                    text = "Strong democratic institutions matter.",
                    sourceIds = listOf("S1"),
                    startMs = 65_000L,
                    endMs = 72_000L
                )
            ),
            status = com.debatecast.app.model.EpisodeStatus.VOICED
        )
        val formatted = com.debatecast.app.data.EpisodeRepository.formatTranscriptForShare(ep)
        assertTrue(formatted.contains("Policy vs Philanthropy"))
        assertTrue(formatted.contains("[1:05] Barack Obama: Strong democratic institutions matter. [S1]"))
        assertTrue(formatted.contains("https://en.wikipedia.org/wiki/Barack_Obama"))
    }
}


