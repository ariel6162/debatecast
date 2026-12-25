package com.debatecast.app

import com.debatecast.app.data.EmbeddedSegment
import com.debatecast.app.data.HostRepository
import com.debatecast.app.data.ItunesSearchParser
import com.debatecast.app.data.RssFeedParser
import com.debatecast.app.data.SpeakerIdentityVerifier
import com.debatecast.app.data.SpeechSegmenter
import com.debatecast.app.data.VerificationDecision
import com.debatecast.app.data.WikidataIdentityResolver
import com.debatecast.app.model.HostKeyUtil
import com.debatecast.app.model.HostProfile
import com.debatecast.app.model.HostVerificationStatus
import com.debatecast.app.model.SampleSourceKind
import com.debatecast.app.model.VerifiedReferenceClip
import com.debatecast.app.model.VoiceProvenance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class Stage1HostUnitTests {

    @Test
    fun `rss parser extracts audio enclosures durations descriptions and skips non-audio`() {
        val rssFixture = """
            <?xml version="1.0" encoding="UTF-8"?>
            <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
              <channel>
                <title>Tech & Science Talks</title>
                <description><![CDATA[<p>Deep conversations on <b>AI</b> &amp; physics.</p>]]></description>
                <item>
                  <title>Episode 42: Guest Interview with Ada Lovelace</title>
                  <guid>ep-42</guid>
                  <pubDate>Tue, 10 Nov 2026 12:00:00 GMT</pubDate>
                  <description><![CDATA[<p>Ada discusses analytical engines & computing.</p>]]></description>
                  <itunes:duration>01:12:30</itunes:duration>
                  <enclosure url="https://cdn.example.com/audio/ep42.mp3" length="52428800" type="audio/mpeg" />
                </item>
                <item>
                  <title>Bonus Video Clip (should be skipped)</title>
                  <guid>ep-video</guid>
                  <enclosure url="https://cdn.example.com/video/clip.mp4" length="9000000" type="video/mp4" />
                </item>
                <item>
                  <title>Episode 41: Short Solo Q&A</title>
                  <guid>ep-41</guid>
                  <itunes:summary>Quick follow-up episode.</itunes:summary>
                  <itunes:duration>15:05</itunes:duration>
                  <enclosure url="https://cdn.example.com/audio/ep41.m4a" length="12345678" type="audio/mp4" />
                </item>
              </channel>
            </rss>
        """.trimIndent()

        val parsed = RssFeedParser.parseRssXml(rssFixture, feedUrl = "https://example.com/feed.xml")
        assertEquals("Tech & Science Talks", parsed.feedTitle)
        assertEquals("https://example.com/feed.xml", parsed.feedUrl)
        assertTrue(parsed.description.contains("Deep conversations on AI & physics."))
        assertEquals(2, parsed.episodes.size)

        val ep1 = parsed.episodes[0]
        assertEquals("Episode 42: Guest Interview with Ada Lovelace", ep1.title)
        assertEquals("https://cdn.example.com/audio/ep42.mp3", ep1.audioUrl)
        assertEquals(52428800L, ep1.audioLengthBytes)
        assertEquals(4350, ep1.durationSec)
        assertTrue(ep1.description.contains("analytical engines"))

        val ep2 = parsed.episodes[1]
        assertEquals("https://cdn.example.com/audio/ep41.m4a", ep2.audioUrl)
        assertEquals(905, ep2.durationSec)
        assertEquals("Quick follow-up episode.", ep2.description)
    }

    @Test
    fun `itunes search parser handles both podcast show and episode fixtures`() {
        val showJson = """
            {
              "resultCount": 3,
              "results": [
                {
                  "collectionId": 1434243584,
                  "collectionName": "Lex Fridman Podcast",
                  "artistName": "Lex Fridman",
                  "feedUrl": "https://lexfridman.com/feed/podcast/",
                  "primaryGenreName": "Technology"
                },
                {
                  "collectionId": 99999,
                  "collectionName": "Broken Entry Without Feed",
                  "artistName": "Unknown"
                },
                {
                  "collectionId": 20001,
                  "collectionName": "Huberman Lab",
                  "artistName": "Andrew Huberman",
                  "trackName": "Lex Fridman on AI and Robotics",
                  "feedUrl": "https://feeds.example.com/huberman.xml",
                  "episodeUrl": "https://cdn.example.com/huberman_lex.mp3",
                  "releaseDate": "2026-08-01T10:00:00Z"
                }
              ]
            }
        """.trimIndent()

        val parsed = ItunesSearchParser.parsePodcastSearchJson(showJson)
        assertEquals(2, parsed.size)
        assertEquals("1434243584", parsed[0].collectionId)
        assertEquals("Lex Fridman Podcast", parsed[0].collectionName)
        assertEquals("https://lexfridman.com/feed/podcast/", parsed[0].feedUrl)
        assertEquals("https://cdn.example.com/huberman_lex.mp3", parsed[1].episodeUrl)
        assertEquals("Lex Fridman on AI and Robotics", parsed[1].trackName)

        assertTrue(ItunesSearchParser.parsePodcastSearchJson("not valid json").isEmpty())
    }

    @Test
    fun `wikidata parser resolves qids descriptions occupations and ranks humans first`() {
        val searchJson = """
            {
              "search": [
                {
                  "id": "Q111111",
                  "label": "Joe Rogan Experience",
                  "description": "podcast hosted by Joe Rogan",
                  "aliases": ["JRE"]
                },
                {
                  "id": "Q335012",
                  "label": "Joe Rogan",
                  "description": "American podcaster, UFC color commentator, and comedian",
                  "aliases": ["Joseph James Rogan"]
                }
              ]
            }
        """.trimIndent()

        val detailsJson = """
            {
              "entities": {
                "Q111111": {
                  "claims": {
                    "P31": [{"mainsnak":{"datavalue":{"value":{"id":"Q24634210"}}}}]
                  },
                  "sitelinks": {"enwiki": {"title": "The Joe Rogan Experience"}}
                },
                "Q335012": {
                  "claims": {
                    "P31": [{"mainsnak":{"datavalue":{"value":{"id":"Q5"}}}}],
                    "P106": [
                      {"mainsnak":{"datavalue":{"value":{"id":"Q15095148"}}}},
                      {"mainsnak":{"datavalue":{"value":{"id":"Q245068"}}}}
                    ]
                  },
                  "sitelinks": {"enwiki": {"title": "Joe Rogan"}}
                }
              }
            }
        """.trimIndent()

        val occLabelsJson = """
            {
              "entities": {
                "Q15095148": {"labels": {"en": {"value": "podcaster"}}},
                "Q245068": {"labels": {"en": {"value": "comedian"}}}
              }
            }
        """.trimIndent()

        val base = WikidataIdentityResolver.parseSearchEntitiesJson(searchJson)
        assertEquals(2, base.size)
        val details = WikidataIdentityResolver.parseEntityDetailsJson(detailsJson)
        val occLabels = WikidataIdentityResolver.parseEntityLabelsJson(occLabelsJson)
        val merged = WikidataIdentityResolver.mergeSearchAndDetails(base, details, occLabels)

        // Human (Q5) must be ranked first ahead of podcast entity
        assertEquals("Q335012", merged[0].qid)
        assertTrue(merged[0].isHuman)
        assertEquals("podcaster, comedian", merged[0].occupation)
        assertEquals("Joe Rogan", merged[0].wikipediaTitle)

        assertEquals("Q111111", merged[1].qid)
        assertFalse(merged[1].isHuman)

        // Keying helper: QID when resolvable, else normalized name
        assertEquals("Q335012", HostKeyUtil.hostKeyFor("q335012", "Joe Rogan"))
        assertEquals("name_joe_rogan", HostKeyUtil.hostKeyFor(null, "Joe Rogan!"))
    }

    @Test
    fun `speaker verifier accepts unique cross-source cluster with cosine at least 0_65`() {
        val targetVec1 = floatArrayOf(0.92f, 0.35f, 0.12f, 0.05f)
        val targetVec2 = floatArrayOf(0.90f, 0.38f, 0.16f, 0.08f)
        val targetVec3 = floatArrayOf(0.88f, 0.42f, 0.10f, 0.04f)
        val hostA = floatArrayOf(-0.10f, 0.20f, 0.95f, 0.22f)
        val hostB = floatArrayOf(0.05f, -0.30f, 0.15f, 0.94f)

        val cos12 = SpeakerIdentityVerifier.cosineSimilarity(targetVec1, targetVec2)
        assertTrue("Expected same-speaker cosine >= 0.95, got $cos12", cos12 >= 0.95f)
        val cosCross = SpeakerIdentityVerifier.cosineSimilarity(targetVec1, hostA)
        assertTrue("Expected different-speaker cosine < 0.3, got $cosCross", cosCross < 0.3f)

        val segments = listOf(
            fakeSeg("s1_target", "show_A", targetVec1, 22f),
            fakeSeg("s1_interviewer", "show_A", hostA, 24f),
            fakeSeg("s2_target", "show_B", targetVec2, 20f),
            fakeSeg("s2_interviewer", "show_B", hostB, 21f),
            fakeSeg("s3_target", "show_C", targetVec3, 19f)
        )

        val decision = SpeakerIdentityVerifier.verifyCrossSource(segments)
        assertTrue("Expected Verified decision, got $decision", decision is VerificationDecision.Verified)
        val verified = decision as VerificationDecision.Verified
        assertEquals(3, verified.winningCluster.distinctSourceCount)
        assertEquals(3, verified.winningCluster.members.size)
        assertTrue(verified.confidence >= 0.90f)
        assertTrue(
            SpeakerIdentityVerifier.cosineSimilarity(verified.winningCluster.centroid, targetVec1) > 0.98f
        )
    }

    @Test
    fun `speaker verifier rejects single-source cluster and co-host tie as ambiguous`() {
        val speakerA1 = floatArrayOf(1.0f, 0.05f, 0.0f, 0.0f)
        val speakerA2 = floatArrayOf(0.99f, 0.08f, 0.02f, 0.0f)

        // Single source only -> MUST NOT auto-verify
        val singleSource = listOf(
            fakeSeg("a1", "only_one_show", speakerA1, 22f),
            fakeSeg("a2", "only_one_show", speakerA2, 21f)
        )
        val singleDecision = SpeakerIdentityVerifier.verifyCrossSource(singleSource)
        assertTrue("Single source must require ear-check", singleDecision is VerificationDecision.Ambiguous)

        // Two co-hosts appearing together in the exact same 2 sources -> MUST trigger ear-check
        val speakerB1 = floatArrayOf(0.0f, 0.0f, 1.0f, 0.05f)
        val speakerB2 = floatArrayOf(0.02f, 0.0f, 0.99f, 0.08f)
        val coHosts = listOf(
            fakeSeg("a_s1", "duo_show_1", speakerA1, 22f),
            fakeSeg("a_s2", "duo_show_2", speakerA2, 23f),
            fakeSeg("b_s1", "duo_show_1", speakerB1, 22f),
            fakeSeg("b_s2", "duo_show_2", speakerB2, 23f)
        )
        val tieDecision = SpeakerIdentityVerifier.verifyCrossSource(coHosts)
        assertTrue("Co-host tie must require ear-check", tieDecision is VerificationDecision.Ambiguous)
        assertEquals(2, (tieDecision as VerificationDecision.Ambiguous).clusters.size)

        // Below 0.65 cosine across 2 sources -> MUST NOT merge or auto-verify
        val lowSim = listOf(
            fakeSeg("x1", "src1", floatArrayOf(1f, 0f, 0f, 0f), 20f),
            fakeSeg("x2", "src2", floatArrayOf(0.45f, 0.89f, 0f, 0f), 20f)
        )
        val lowDecision = SpeakerIdentityVerifier.verifyCrossSource(lowSim)
        assertTrue("Cosine 0.45 (< 0.65) must be ambiguous", lowDecision is VerificationDecision.Ambiguous)
    }

    @Test
    fun `vad speech segmenter extracts clean speech and rejects flat tone noise and clipping`() {
        val sr = 16000
        // 1. Clean speech-like synthetic PCM: 2s silence + 8s syllabically modulated voice harmonics + 2s silence
        val cleanPcm = FloatArray(sr * 12)
        val rng = Random(42)
        for (i in cleanPcm.indices) {
            // Very low background room noise (~ -45 dB)
            var v = (rng.nextGaussian() * 0.002).toFloat()
            val t = i.toFloat() / sr
            if (t in 2.0f..10.0f) {
                // 3.5 Hz syllable envelope with short natural breaths every ~2.2s
                val breath = if ((t % 2.2f) > 1.95f) 0.05f else 1.0f
                val sylEnv = (0.35f + 0.65f * abs(sin(PI * 3.5 * t)).toFloat()) * breath
                val voiced = (
                    0.55 * sin(2.0 * PI * 145.0 * t) +
                        0.30 * sin(2.0 * PI * 290.0 * t) +
                        0.15 * sin(2.0 * PI * 580.0 * t)
                    ).toFloat()
                v += 0.25f * sylEnv * voiced
            }
            cleanPcm[i] = v.coerceIn(-0.95f, 0.95f)
        }

        val accepted = SpeechSegmenter.extractCleanSegments(cleanPcm, sr)
        assertTrue("Expected at least 1 clean speech segment, got $accepted", accepted.isNotEmpty())
        val best = accepted.first()
        assertTrue("Duration should be 5..15s, got ${best.durationSec}", best.durationSec in 5.0f..15.0f)
        assertTrue("SNR should be >= 18 dB on clean speech, got ${best.snrDb}", best.snrDb >= 18.0f)
        assertTrue("Segment should start near 2s, got ${best.startSec}", best.startSec in 1.5f..2.6f)

        // 2. Flat continuous wall-of-sound tone (simulating sustained music/overlap bed) -> rejected
        val flatMusic = FloatArray(sr * 8) { i ->
            val t = i.toFloat() / sr
            (0.35 * sin(2.0 * PI * 220.0 * t) + 0.25 * sin(2.0 * PI * 330.0 * t)).toFloat()
        }
        val musicAccepted = SpeechSegmenter.extractCleanSegments(flatMusic, sr)
        assertTrue("Flat continuous non-modulated audio must be rejected", musicAccepted.isEmpty())

        // 3. High-ZCR broadband white noise -> rejected
        val whiteNoise = FloatArray(sr * 8) { (rng.nextFloat() * 2f - 1f) * 0.25f }
        val noiseAccepted = SpeechSegmenter.extractCleanSegments(whiteNoise, sr)
        assertTrue("Broadband white noise must be rejected", noiseAccepted.isEmpty())

        // 4. Heavily clipped signal -> rejected
        val clipped = FloatArray(sr * 8) { i ->
            val t = i.toFloat() / sr
            if (sin(2.0 * PI * 200.0 * t) >= 0) 0.99f else -0.99f
        }
        val clippedAccepted = SpeechSegmenter.extractCleanSegments(clipped, sr)
        assertTrue("Heavily clipped audio must be rejected", clippedAccepted.isEmpty())
    }

    @Test
    fun `host repository persists keyed by wikidata qid and deletes cleanly`() {
        val tempDir = File(System.getProperty("java.io.tmpdir"), "debatecast_host_repo_test_${System.nanoTime()}")
        try {
            val repo = HostRepository(tempDir)
            val clipDir = repo.getHostClipsDir("Q76")
            val clipFile = File(clipDir, "clip_1.wav").apply { writeBytes(ByteArray(128)) }
            val prov = VoiceProvenance(
                sourceId = "rss_show:123",
                sourceKind = SampleSourceKind.PODCAST_RSS,
                sourceTitle = "Sample Podcast",
                sourceUrl = "https://cdn.example.com/ep1.mp3",
                feedUrl = "https://example.com/feed.xml",
                clipStartSec = 10f,
                clipEndSec = 20f,
                snrDb = 24f
            )
            val host = HostProfile(
                id = "Q76",
                displayName = "Barack Obama",
                normalizedName = "barack_obama",
                wikidataQid = "Q76",
                description = "44th president of the United States",
                occupation = "politician, lawyer",
                verificationStatus = HostVerificationStatus.VERIFIED_AUTO,
                verificationConfidence = 0.84f,
                referenceClips = listOf(
                    VerifiedReferenceClip(
                        clipId = "clip_1",
                        wavPath = clipFile.absolutePath,
                        durationSec = 10f,
                        provenance = prov
                    )
                ),
                speakerEmbedding = listOf(0.6f, 0.8f),
                embeddingModelId = "3dspeaker_speech_campplus_sv_en_voxceleb_16k",
                provenance = listOf(prov),
                rssFeedUrls = listOf("https://example.com/feed.xml"),
                createdAtMs = 1000L,
                updatedAtMs = 2000L
            )
            repo.saveHost(host)

            // Reload from disk in a fresh repository instance
            val repo2 = HostRepository(tempDir)
            val loaded = repo2.findByQidOrName("Q76", "Barack Obama")
            assertNotNull(loaded)
            assertEquals("Q76", loaded!!.id)
            assertEquals(HostVerificationStatus.VERIFIED_AUTO, loaded.verificationStatus)
            assertEquals(2, loaded.speakerEmbedding.size)
            assertEquals(1, loaded.referenceClips.size)
            assertEquals("https://example.com/feed.xml", loaded.rssFeedUrls.first())

            // Lookup by normalized name when QID omitted
            assertNotNull(repo2.findByQidOrName(null, "Barack Obama"))

            // Delete cleans up both JSON and clip folder
            repo2.deleteHost("Q76")
            assertNull(repo2.getHost("Q76"))
            assertFalse(clipFile.exists())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    private fun fakeSeg(id: String, sourceId: String, emb: FloatArray, snr: Float): EmbeddedSegment {
        return EmbeddedSegment(
            segmentId = id,
            sourceId = sourceId,
            wavPath = "/tmp/$id.wav",
            previewWavPath = "/tmp/${id}_5s.wav",
            durationSec = 9.0f,
            snrDb = snr,
            qualityScore = 2.0f,
            embedding = emb,
            provenance = VoiceProvenance(
                sourceId = sourceId,
                sourceKind = SampleSourceKind.PODCAST_RSS,
                sourceTitle = "Podcast $sourceId",
                sourceUrl = "https://example.com/$sourceId.mp3",
                clipStartSec = 5f,
                clipEndSec = 14f,
                snrDb = snr
            )
        )
    }
}
