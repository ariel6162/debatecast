package com.debatecast.app

import com.debatecast.app.data.EmbeddedSegment
import com.debatecast.app.data.HarvestCandidateSelector
import com.debatecast.app.data.HarvestDiagnostics
import com.debatecast.app.data.HostCreationDiagnostics
import com.debatecast.app.data.HostRepository
import com.debatecast.app.data.ItunesSearchParser
import com.debatecast.app.data.RssEpisodeItem
import com.debatecast.app.data.RssFeedInfo
import com.debatecast.app.data.RssFeedParser
import com.debatecast.app.data.RssFirstSampleHarvester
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
    fun `candidate scoring ranks name-in-artist first keeps description matches and low-priority no-match and dedupes`() {
        val showsJson = """
            {
              "resultCount": 3,
              "results": [
                {
                  "collectionId": 1001,
                  "collectionName": "Signal and Noise",
                  "artistName": "Metro Audio Network",
                  "feedUrl": "https://feeds.example.com/signal.xml"
                },
                {
                  "collectionId": 1002,
                  "collectionName": "Future Dispatch",
                  "artistName": "Jordan Vance",
                  "feedUrl": "https://feeds.example.com/future.xml"
                },
                {
                  "collectionId": 1003,
                  "collectionName": "Daily Tech Brief",
                  "artistName": "Global Media",
                  "feedUrl": "https://feeds.example.com/daily.xml"
                }
              ]
            }
        """.trimIndent()

        val directEpisodesJson = """
            {
              "resultCount": 2,
              "results": [
                {
                  "collectionId": 2001,
                  "collectionName": "Deep Dive Weekly",
                  "artistName": "Civic Radio",
                  "trackName": "Frontier Models in 2026",
                  "description": "Tech columnist Jordan Vance joins the desk to debate AI safety.",
                  "feedUrl": "https://feeds.example.com/deepdive.xml",
                  "episodeUrl": "https://cdn.example.com/deepdive_ep88.mp3"
                },
                {
                  "collectionId": 2002,
                  "collectionName": "Policy Desk",
                  "artistName": "Policy Network",
                  "trackName": "Jordan Vance on Digital Regulation",
                  "description": "Weekly policy analysis.",
                  "feedUrl": "https://feeds.example.com/policy.xml",
                  "episodeUrl": "https://cdn.example.com/policy_ep12.mp3"
                }
              ]
            }
        """.trimIndent()

        val interviewEpisodesJson = """
            {
              "resultCount": 2,
              "results": [
                {
                  "collectionId": 3001,
                  "collectionName": "Studio Hour",
                  "artistName": "Public Media",
                  "trackName": "Friday Media Roundtable",
                  "description": "A wide-ranging conversation on technology and culture.",
                  "feedUrl": "https://feeds.example.com/studio.xml",
                  "episodeUrl": "https://cdn.example.com/studio_ep5.mp3"
                },
                {
                  "collectionId": 2001,
                  "collectionName": "Deep Dive Weekly",
                  "artistName": "Civic Radio",
                  "trackName": "Duplicate Show Entry",
                  "description": "Another episode from the same collectionId.",
                  "feedUrl": "https://feeds.example.com/deepdive.xml",
                  "episodeUrl": "https://cdn.example.com/deepdive_ep87.mp3"
                }
              ]
            }
        """.trimIndent()

        val shows = ItunesSearchParser.parsePodcastSearchJson(showsJson)
        val directEps = ItunesSearchParser.parsePodcastSearchJson(directEpisodesJson)
        val interviewEps = ItunesSearchParser.parsePodcastSearchJson(interviewEpisodesJson)

        assertTrue(directEps[0].description.contains("Jordan Vance"))

        val ranked = HarvestCandidateSelector.buildInitialCandidates(
            hostName = "Jordan Vance",
            podcastShows = shows,
            directEpisodes = directEps,
            interviewEpisodes = interviewEps
        )

        // 6 unique collectionIds (2001 deduped across direct & interview queries)
        assertEquals(6, ranked.size)
        assertEquals(6, ranked.map { it.independentGroupKey }.distinct().size)

        // Name-in-artist ranked first
        assertEquals("1002", ranked[0].collectionId)
        assertEquals("artist_name", ranked[0].matchReason)

        // Episode title match next, then episode description-only match
        assertEquals("2002", ranked[1].collectionId)
        assertEquals("episode_title", ranked[1].matchReason)
        assertEquals("2001", ranked[2].collectionId)
        assertEquals("episode_description", ranked[2].matchReason)
        // Dedupe kept the matching direct episode URL for 2001, not the unmatched duplicate
        assertEquals("https://cdn.example.com/deepdive_ep88.mp3", ranked[2].directEpisodeUrl)

        // Top-ranked no-match shows and no-match episode kept at lower priority (not dropped)
        assertEquals("1001", ranked[3].collectionId)
        assertFalse(ranked[3].hasTextualMatch)
        assertEquals("1003", ranked[4].collectionId)
        assertFalse(ranked[4].hasTextualMatch)
        assertEquals("3001", ranked[5].collectionId)
        assertFalse(ranked[5].hasTextualMatch)
        assertTrue(ranked[0].initialScore > ranked[2].initialScore)
        assertTrue(ranked[2].initialScore > ranked[3].initialScore)
        assertTrue(ranked[3].initialScore > ranked[5].initialScore)
    }

    @Test
    fun `feed evaluation promotes co-host feed description and falls back to latest episode when unmentioned`() {
        val showsJson = """
            {
              "resultCount": 3,
              "results": [
                {
                  "collectionId": 1001,
                  "collectionName": "Signal and Noise",
                  "artistName": "Metro Audio Network",
                  "feedUrl": "https://feeds.example.com/signal.xml"
                },
                {
                  "collectionId": 1002,
                  "collectionName": "Future Dispatch",
                  "artistName": "Jordan Vance",
                  "feedUrl": "https://feeds.example.com/future.xml"
                },
                {
                  "collectionId": 1003,
                  "collectionName": "Mystery Network Show",
                  "artistName": "Network Syndication",
                  "feedUrl": "https://feeds.example.com/mystery.xml"
                }
              ]
            }
        """.trimIndent()
        val guestEpJson = """
            {
              "resultCount": 1,
              "results": [
                {
                  "collectionId": 2001,
                  "collectionName": "Longform Chat",
                  "artistName": "Host B",
                  "trackName": "Bonus Talk",
                  "description": "Featuring guest Jordan Vance on modern journalism.",
                  "feedUrl": "https://feeds.example.com/longform.xml",
                  "episodeUrl": "https://cdn.example.com/longform_guest_jordan.mp3"
                }
              ]
            }
        """.trimIndent()

        val initial = HarvestCandidateSelector.buildInitialCandidates(
            hostName = "Jordan Vance",
            podcastShows = ItunesSearchParser.parsePodcastSearchJson(showsJson),
            directEpisodes = ItunesSearchParser.parsePodcastSearchJson(guestEpJson)
        )
        val byId = initial.associateBy { it.collectionId }

        // Co-host show: title & episodes lack host name, but RSS feed description names Jordan Vance
        val cohostFeed = RssFeedInfo(
            feedTitle = "Signal and Noise",
            feedUrl = "https://feeds.example.com/signal.xml",
            description = "Each week, Jordan Vance and Samira Patel unpack the biggest stories in tech.",
            episodes = listOf(
                RssEpisodeItem(
                    title = "Episode 210: Chip Export Rules",
                    audioUrl = "https://cdn.example.com/signal_210.mp3",
                    description = "We break down semiconductor supply chains."
                )
            )
        )
        val ownFeed = RssFeedInfo(
            feedTitle = "Future Dispatch",
            feedUrl = "https://feeds.example.com/future.xml",
            description = "Weekly essays.",
            episodes = listOf(
                RssEpisodeItem(
                    title = "Episode 40: New Interfaces",
                    audioUrl = "https://cdn.example.com/future_40.mp3"
                )
            )
        )
        // Unmentioned anywhere: neither iTunes nor RSS mentions host -> still tries latest episode at low priority
        val unmentionedFeed = RssFeedInfo(
            feedTitle = "Mystery Network Show",
            feedUrl = "https://feeds.example.com/mystery.xml",
            description = "Conversations about science and society.",
            episodes = listOf(
                RssEpisodeItem(
                    title = "Episode 12: Ocean Currents",
                    audioUrl = "https://cdn.example.com/mystery_12.mp3"
                )
            )
        )
        // Guest feed where matching episode scrolled off recent RSS items -> preserves directEpisodeUrl
        val scrolledGuestFeed = RssFeedInfo(
            feedTitle = "Longform Chat",
            feedUrl = "https://feeds.example.com/longform.xml",
            description = "In-depth interviews by Host B.",
            episodes = listOf(
                RssEpisodeItem(
                    title = "Episode 300: Unrelated Guest",
                    audioUrl = "https://cdn.example.com/longform_300.mp3"
                )
            )
        )

        val evalCohost = HarvestCandidateSelector.evaluateFeedForHost(byId["1001"]!!, cohostFeed, "Jordan Vance")
        val evalOwn = HarvestCandidateSelector.evaluateFeedForHost(byId["1002"]!!, ownFeed, "Jordan Vance")
        val evalUnmentioned = HarvestCandidateSelector.evaluateFeedForHost(byId["1003"]!!, unmentionedFeed, "Jordan Vance")
        val evalGuest = HarvestCandidateSelector.evaluateFeedForHost(byId["2001"]!!, scrolledGuestFeed, "Jordan Vance")

        assertNotNull(evalCohost)
        assertNotNull(evalOwn)
        assertNotNull(evalUnmentioned)
        assertNotNull(evalGuest)

        // Co-host show picks latest episode & gets promoted via feed_description
        assertEquals("https://cdn.example.com/signal_210.mp3", evalCohost!!.episodeUrl)
        assertEquals("feed_description", evalCohost.matchReason)
        assertTrue(evalCohost.feedVerifiedHost)

        // Unmentioned show still tries latest episode rather than returning null
        assertEquals("https://cdn.example.com/mystery_12.mp3", evalUnmentioned!!.episodeUrl)
        assertFalse(evalUnmentioned.feedVerifiedHost)

        // Guest episode preserves directEpisodeUrl instead of unrelated latest RSS episode
        assertEquals("https://cdn.example.com/longform_guest_jordan.mp3", evalGuest!!.episodeUrl)

        val ranked = HarvestCandidateSelector.rankEvaluatedCandidates(
            listOf(evalUnmentioned, evalGuest, evalCohost, evalOwn!!)
        )
        // Order: name-in-artist (1002) > feed_description co-host (1001) > guest desc match (2001) > unmentioned (1003)
        assertEquals("1002", ranked[0].candidate.collectionId)
        assertEquals("1001", ranked[1].candidate.collectionId)
        assertEquals("2001", ranked[2].candidate.collectionId)
        assertEquals("1003", ranked[3].candidate.collectionId)
    }

    @Test
    fun `range slicing produces three bounded slices for long episodes`() {
        val longSlices = RssFirstSampleHarvester.computeRangeSlices(40_000_000L)
        assertEquals(3, longSlices.size)
        assertTrue(longSlices[0].first in 200_000L..1_200_000L)
        assertTrue(longSlices[1].first >= 14_000_000L)
        assertTrue(longSlices[2].first >= 26_000_000L)
        for ((start, end) in longSlices) {
            assertTrue(end > start)
            assertTrue(end - start <= RssFirstSampleHarvester.SLICE_SIZE_BYTES)
            assertTrue(end < 40_000_000L)
        }

        val unknownSlices = RssFirstSampleHarvester.computeRangeSlices(0L)
        assertEquals(3, unknownSlices.size)
        assertTrue(unknownSlices[0].first > 0L)

        val shortSlices = RssFirstSampleHarvester.computeRangeSlices(300_000L)
        assertEquals(1, shortSlices.size)
        assertEquals(0L, shortSlices[0].first)
        assertEquals(299_999L, shortSlices[0].second)
    }

    @Test
    fun `segmenter relaxed retry accepts noisy speech rejected by strict and splits long speech`() {
        val sr = 16000
        val rng = Random(1234)

        // 1. Noisy speech fixture (~9.5 dB SNR): low-pass room noise (~0.045 RMS) + 8s modulated speech (~0.135 RMS)
        val noisyPcm = FloatArray(sr * 12)
        var noiseState = 0f
        for (i in noisyPcm.indices) {
            // Simple 1-pole low-pass filtered noise (realistic room/HVAC background, low ZCR)
            val white = rng.nextGaussian().toFloat()
            noiseState = 0.80f * noiseState + 0.20f * white
            var v = noiseState * 0.13f
            val t = i.toFloat() / sr
            if (t in 2.0f..10.0f) {
                val breath = if ((t % 2.4f) > 2.15f) 0.08f else 1.0f
                val sylEnv = (0.35f + 0.65f * abs(sin(PI * 3.4 * t)).toFloat()) * breath
                val voiced = (
                    0.55 * sin(2.0 * PI * 150.0 * t) +
                        0.30 * sin(2.0 * PI * 300.0 * t) +
                        0.15 * sin(2.0 * PI * 600.0 * t)
                    ).toFloat()
                v += 0.36f * sylEnv * voiced
            }
            noisyPcm[i] = v.coerceIn(-0.92f, 0.92f)
        }

        val strictOnly = SpeechSegmenter.extractCleanSegments(noisyPcm, sr, config = SpeechSegmenter.STRICT_CONFIG)
        assertTrue("Noisy ~9.5dB speech must be rejected by strict config, got $strictOnly", strictOnly.isEmpty())

        val fallbackOutcome = SpeechSegmenter.extractCleanSegmentsWithFallback(noisyPcm, sr)
        assertTrue("Relaxed fallback should accept noisy speech", fallbackOutcome.segments.isNotEmpty())
        assertTrue("Expected usedRelaxedConfig=true", fallbackOutcome.usedRelaxedConfig)
        assertTrue("Expected strict rejection reasons recorded", fallbackOutcome.strictRejectionCounts.isNotEmpty())
        val seg = fallbackOutcome.segments.first()
        assertTrue("Duration should be 5..15s, got ${seg.durationSec}", seg.durationSec in 5.0f..15.0f)
        assertTrue("SNR should be between 8 and 12 dB, got ${seg.snrDb}", seg.snrDb in 8.0f..12.0f)

        // 2. Flat continuous tone still rejected even with relaxed retry
        val flatMusic = FloatArray(sr * 8) { i ->
            val t = i.toFloat() / sr
            (0.35 * sin(2.0 * PI * 220.0 * t) + 0.25 * sin(2.0 * PI * 330.0 * t)).toFloat()
        }
        val flatOutcome = SpeechSegmenter.extractCleanSegmentsWithFallback(flatMusic, sr)
        assertTrue("Flat tone must stay rejected after relaxed retry", flatOutcome.segments.isEmpty())
        assertTrue(flatOutcome.activeRejectionCounts.isNotEmpty())

        // 3. Long continuous speech (24s) is split into multiple 5-15s windows
        val longSpeech = FloatArray(sr * 26)
        for (i in longSpeech.indices) {
            var v = (rng.nextGaussian() * 0.002).toFloat()
            val t = i.toFloat() / sr
            if (t in 1.0f..25.0f) {
                val breath = if ((t % 3.0f) > 2.80f) 0.05f else 1.0f
                val sylEnv = (0.35f + 0.65f * abs(sin(PI * 3.6 * t)).toFloat()) * breath
                val voiced = (
                    0.55 * sin(2.0 * PI * 140.0 * t) +
                        0.30 * sin(2.0 * PI * 280.0 * t) +
                        0.15 * sin(2.0 * PI * 560.0 * t)
                    ).toFloat()
                v += 0.25f * sylEnv * voiced
            }
            longSpeech[i] = v.coerceIn(-0.95f, 0.95f)
        }
        val splitSegments = SpeechSegmenter.extractCleanSegments(longSpeech, sr, maxSegments = 4)
        assertTrue("Expected >= 2 split segments from 24s speech, got ${splitSegments.size}", splitSegments.size >= 2)
        for (s in splitSegments) {
            assertTrue("Each split segment must be 5..15s, got ${s.durationSec}", s.durationSec in 5.0f..15.0f)
        }
    }

    @Test
    fun `host creation diagnostics reports candidates bytes decoded seconds and top rejection reasons`() {
        val diag = HarvestDiagnostics(
            itunesShowResults = 6,
            itunesEpisodeResults = 14,
            candidatesFound = 8,
            candidatesTried = 5,
            rssFeedsParsed = 4,
            sourcesDownloaded = 3,
            slicesDownloaded = 7,
            totalBytesDownloaded = 3_220_000L,
            fallbackCandidatesTried = 1
        )
        val noAudioMsg = HostCreationDiagnostics.formatNoAudioFailure(
            "Jordan Vance",
            diag.copy(sourcesDownloaded = 0, slicesDownloaded = 0, totalBytesDownloaded = 0L)
        )
        assertTrue(noAudioMsg.contains("5/8"))
        assertTrue(noAudioMsg.contains("6 shows"))
        assertTrue(noAudioMsg.contains("0 sources"))

        val noSegMsg = HostCreationDiagnostics.formatNoSegmentsFailure(
            hostName = "Jordan Vance",
            harvest = diag,
            decodedSeconds = 94.5f,
            decodeFailures = 1,
            rejectedSegmentCounts = mapOf(
                "low_snr" to 5,
                "flat_music_or_overlap" to 3,
                "clipped" to 1,
                "too_short" to 2
            )
        )
        assertTrue(noSegMsg.contains("Tried 5 candidates"))
        assertTrue(noSegMsg.contains("3 sources"))
        assertTrue(noSegMsg.contains("3.2 MB"))
        assertTrue(noSegMsg.contains("94.5s"))
        assertTrue(noSegMsg.contains("rejected 11 segments"))
        assertTrue(noSegMsg.contains("low_snr=5"))
        assertTrue(noSegMsg.contains("flat_music_or_overlap=3"))
        assertTrue(noSegMsg.contains("too_short=2"))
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
