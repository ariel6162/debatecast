package com.debatecast.app.data

import android.content.Context
import com.debatecast.app.model.HostKeyUtil
import com.debatecast.app.model.SampleSourceKind
import com.debatecast.app.util.AppLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.net.URI
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import javax.xml.parsers.DocumentBuilderFactory

data class ItunesPodcastResult(
    val collectionId: String,
    val collectionName: String,
    val artistName: String,
    val feedUrl: String,
    val episodeUrl: String = "",
    val trackName: String = "",
    val description: String = "",
    val releaseDate: String = "",
    val primaryGenreName: String = ""
)

data class RssEpisodeItem(
    val title: String,
    val audioUrl: String,
    val audioType: String = "",
    val audioLengthBytes: Long = 0L,
    val description: String = "",
    val pubDate: String = "",
    val guid: String = "",
    val durationSec: Int = 0
)

data class RssFeedInfo(
    val feedTitle: String,
    val feedUrl: String,
    val description: String = "",
    val author: String = "",
    val episodes: List<RssEpisodeItem> = emptyList()
)

data class HarvestedRawSample(
    val sourceId: String,
    val sourceKind: SampleSourceKind,
    val sourceTitle: String,
    val sourceUrl: String,
    val feedUrl: String? = null,
    val localFile: File,
    val byteStart: Long = 0L,
    val byteEnd: Long = 0L,
    val trimStartSec: Float = 0f,
    val trimEndSec: Float = 0f,
    val sampleTranscript: String = "",
    val showNoteSnippet: String = "",
    val isPreVerifiedCatalog: Boolean = false
)

data class HarvestDiagnostics(
    val itunesShowResults: Int = 0,
    val itunesEpisodeResults: Int = 0,
    val candidatesFound: Int = 0,
    val candidatesTried: Int = 0,
    val rssFeedsParsed: Int = 0,
    val sourcesDownloaded: Int = 0,
    val slicesDownloaded: Int = 0,
    val totalBytesDownloaded: Long = 0L,
    val fallbackCandidatesTried: Int = 0
)

data class HarvestResult(
    val samples: List<HarvestedRawSample>,
    val rssFeedUrls: List<String> = emptyList(),
    val showNotesSnippets: List<String> = emptyList(),
    val warnings: List<String> = emptyList(),
    val diagnostics: HarvestDiagnostics = HarvestDiagnostics()
)

data class HarvestCandidate(
    val independentGroupKey: String,
    val collectionId: String,
    val collectionName: String,
    val artistName: String,
    val feedUrl: String,
    val directEpisodeUrl: String = "",
    val directEpisodeTitle: String = "",
    val directEpisodeDescription: String = "",
    val isOwnShow: Boolean = false,
    val hasDirectEpisodeMatch: Boolean = false,
    val hasTextualMatch: Boolean = false,
    val initialScore: Int = 0,
    val rankBonus: Int = 0,
    val matchReason: String = "itunes_rank_fallback",
    val fromPodcastSearch: Boolean = false
)

data class EvaluatedFeedCandidate(
    val candidate: HarvestCandidate,
    val finalScore: Int,
    val matchReason: String,
    val episodeUrl: String,
    val episodeTitle: String,
    val episodeLengthBytes: Long = 0L,
    val showNote: String = "",
    val feedTitle: String = "",
    val feedDescription: String = "",
    val feedVerifiedHost: Boolean = false
)

/**
 * Modular sample harvesting interface (Stage 1 phone-only RSS-first implementation;
 * extensible for Phase 2 home-PC yt-dlp harvester).
 */
interface SampleHarvester {
    suspend fun harvestSamples(
        hostName: String,
        wikidataQid: String? = null,
        targetSourceCount: Int = 3,
        allowCatalogShortCircuit: Boolean = true,
        onStatus: (String) -> Unit = {}
    ): HarvestResult
}

/**
 * Pure parser for iTunes Search API responses (`entity=podcast` and `entity=podcastEpisode`).
 */
object ItunesSearchParser {
    private val json = Json { ignoreUnknownKeys = true }

    fun parsePodcastSearchJson(rawJson: String): List<ItunesPodcastResult> {
        val root = try {
            json.parseToJsonElement(rawJson).jsonObject
        } catch (_: Exception) {
            return emptyList()
        }
        val results = root["results"]?.jsonArray ?: return emptyList()
        val out = ArrayList<ItunesPodcastResult>(results.size)
        for (elem in results) {
            val obj = elem as? JsonObject ?: continue
            val colId = obj["collectionId"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val colName = obj["collectionName"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val artist = obj["artistName"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val feedUrl = obj["feedUrl"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val episodeUrl = obj["episodeUrl"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val trackName = obj["trackName"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val description = obj["description"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                .ifBlank { obj["shortDescription"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty() }
            val releaseDate = obj["releaseDate"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val genre = obj["primaryGenreName"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (feedUrl.isBlank() && episodeUrl.isBlank()) continue
            out.add(
                ItunesPodcastResult(
                    collectionId = colId.ifBlank { feedUrl.ifBlank { episodeUrl }.hashCode().toString() },
                    collectionName = colName.ifBlank { trackName },
                    artistName = artist,
                    feedUrl = feedUrl,
                    episodeUrl = episodeUrl,
                    trackName = trackName,
                    description = description,
                    releaseDate = releaseDate,
                    primaryGenreName = genre
                )
            )
        }
        return out
    }
}

/**
 * Pure, general candidate scoring, deduplication, and episode selection for iTunes + RSS harvesting.
 * Trusts iTunes relevance ranking while preferring textual matches (artist > collection > feed desc >
 * episode title > episode desc > last-name matches > unconfirmed iTunes rank fallbacks).
 */
object HarvestCandidateSelector {

    private const val MAX_UNMATCHED_EPISODES_PER_QUERY = 5

    fun buildInitialCandidates(
        hostName: String,
        podcastShows: List<ItunesPodcastResult>,
        directEpisodes: List<ItunesPodcastResult> = emptyList(),
        interviewEpisodes: List<ItunesPodcastResult> = emptyList()
    ): List<HarvestCandidate> {
        val fullName = normalizeText(hostName)
        if (fullName.isBlank()) return emptyList()
        val lastName = extractLastName(fullName)

        val merged = LinkedHashMap<String, HarvestCandidate>()

        fun upsert(cand: HarvestCandidate) {
            val existing = merged[cand.independentGroupKey]
            if (existing == null) {
                merged[cand.independentGroupKey] = cand
            } else {
                val preferIncomingDirect = when {
                    cand.directEpisodeUrl.isBlank() -> false
                    existing.directEpisodeUrl.isBlank() -> true
                    cand.hasDirectEpisodeMatch && !existing.hasDirectEpisodeMatch -> true
                    cand.hasDirectEpisodeMatch == existing.hasDirectEpisodeMatch &&
                        cand.initialScore > existing.initialScore -> true
                    else -> false
                }
                val incomingHigher = cand.initialScore > existing.initialScore
                merged[cand.independentGroupKey] = existing.copy(
                    collectionName = existing.collectionName.ifBlank { cand.collectionName },
                    artistName = existing.artistName.ifBlank { cand.artistName },
                    feedUrl = existing.feedUrl.ifBlank { cand.feedUrl },
                    directEpisodeUrl = if (preferIncomingDirect) cand.directEpisodeUrl else existing.directEpisodeUrl,
                    directEpisodeTitle = if (preferIncomingDirect) cand.directEpisodeTitle else existing.directEpisodeTitle,
                    directEpisodeDescription = if (preferIncomingDirect) {
                        cand.directEpisodeDescription
                    } else {
                        existing.directEpisodeDescription
                    },
                    isOwnShow = existing.isOwnShow || cand.isOwnShow,
                    hasDirectEpisodeMatch = existing.hasDirectEpisodeMatch || cand.hasDirectEpisodeMatch,
                    hasTextualMatch = existing.hasTextualMatch || cand.hasTextualMatch,
                    initialScore = maxOf(existing.initialScore, cand.initialScore),
                    rankBonus = maxOf(existing.rankBonus, cand.rankBonus),
                    matchReason = if (incomingHigher) cand.matchReason else existing.matchReason,
                    fromPodcastSearch = existing.fromPodcastSearch || cand.fromPodcastSearch
                )
            }
        }

        // 1. Podcast shows: accept all top iTunes results with a feedUrl; rank strong matches highest
        podcastShows.forEachIndexed { idx, show ->
            if (show.feedUrl.isBlank()) return@forEachIndexed
            val rankBonus = (9 - idx).coerceAtLeast(0)
            val scored = scoreItunesItem(
                item = show,
                fullName = fullName,
                lastName = lastName,
                isShowResult = true,
                rankBonus = rankBonus
            )
            val groupKey = "rss_show:${show.collectionId}"
            upsert(
                HarvestCandidate(
                    independentGroupKey = groupKey,
                    collectionId = show.collectionId,
                    collectionName = show.collectionName,
                    artistName = show.artistName,
                    feedUrl = show.feedUrl,
                    directEpisodeUrl = show.episodeUrl,
                    directEpisodeTitle = show.trackName,
                    directEpisodeDescription = show.description,
                    isOwnShow = scored.isOwnShow,
                    hasDirectEpisodeMatch = scored.hasDirectEpisodeMatch,
                    hasTextualMatch = scored.hasTextualMatch,
                    initialScore = scored.score,
                    rankBonus = rankBonus,
                    matchReason = scored.reason,
                    fromPodcastSearch = true
                )
            )
        }

        // 2. Episodes from both "<name>" and "<name> interview" queries
        fun ingestEpisodes(episodes: List<ItunesPodcastResult>) {
            var unmatchedKept = 0
            episodes.forEachIndexed { idx, ep ->
                if (ep.feedUrl.isBlank() && ep.episodeUrl.isBlank()) return@forEachIndexed
                val rankBonus = (9 - idx).coerceAtLeast(0)
                val scored = scoreItunesItem(
                    item = ep,
                    fullName = fullName,
                    lastName = lastName,
                    isShowResult = false,
                    rankBonus = rankBonus
                )
                if (!scored.hasTextualMatch) {
                    if (unmatchedKept >= MAX_UNMATCHED_EPISODES_PER_QUERY) return@forEachIndexed
                    unmatchedKept++
                }
                val groupKey = "rss_show:${ep.collectionId}"
                upsert(
                    HarvestCandidate(
                        independentGroupKey = groupKey,
                        collectionId = ep.collectionId,
                        collectionName = ep.collectionName.ifBlank { ep.trackName },
                        artistName = ep.artistName,
                        feedUrl = ep.feedUrl,
                        directEpisodeUrl = ep.episodeUrl,
                        directEpisodeTitle = ep.trackName,
                        directEpisodeDescription = ep.description,
                        isOwnShow = scored.isOwnShow,
                        hasDirectEpisodeMatch = scored.hasDirectEpisodeMatch,
                        hasTextualMatch = scored.hasTextualMatch,
                        initialScore = scored.score,
                        rankBonus = rankBonus,
                        matchReason = scored.reason,
                        fromPodcastSearch = false
                    )
                )
            }
        }

        ingestEpisodes(directEpisodes)
        ingestEpisodes(interviewEpisodes)

        return merged.values.sortedWith(
            compareByDescending<HarvestCandidate> { it.initialScore }
                .thenByDescending { it.fromPodcastSearch }
        )
    }

    /**
     * Evaluates a parsed RSS feed against the target host name:
     * - Boosts shows whose feed title, author, description, or episodes mention the host/last name.
     * - Chooses the best episode: matching episode > matching direct iTunes episode > latest episode
     *   for co-host/own show > direct iTunes episode > latest episode of top candidate (never drops
     *   solely because the host name wasn't found in text).
     */
    fun evaluateFeedForHost(
        candidate: HarvestCandidate,
        feed: RssFeedInfo?,
        hostName: String
    ): EvaluatedFeedCandidate? {
        val fullName = normalizeText(hostName)
        val lastName = extractLastName(fullName)
        val rankBonus = candidate.rankBonus.coerceIn(0, 9)

        if (feed != null && feed.episodes.isNotEmpty()) {
            val feedAuthorOrTitleFull =
                containsTerm(feed.author, fullName) || containsTerm(feed.feedTitle, fullName)
            val feedDescFull = containsTerm(feed.description, fullName)
            val feedAuthorOrTitleLast = lastName != null &&
                (containsTerm(feed.author, lastName) || containsTerm(feed.feedTitle, lastName))
            val feedDescLast = lastName != null && containsTerm(feed.description, lastName)

            val epTitleFull = feed.episodes.firstOrNull { containsTerm(it.title, fullName) }
            val epDescFull = if (epTitleFull == null) {
                feed.episodes.firstOrNull { containsTerm(it.description, fullName) }
            } else {
                null
            }
            val epTitleLast = if (epTitleFull == null && epDescFull == null && lastName != null) {
                feed.episodes.firstOrNull { containsTerm(it.title, lastName) }
            } else {
                null
            }
            val epDescLast = if (epTitleFull == null && epDescFull == null && epTitleLast == null && lastName != null) {
                feed.episodes.firstOrNull { containsTerm(it.description, lastName) }
            } else {
                null
            }

            val (feedScore, feedReason) = when {
                containsTerm(feed.author, fullName) -> (120 + rankBonus) to "feed_author"
                containsTerm(feed.feedTitle, fullName) -> (105 + rankBonus) to "feed_title"
                feedDescFull -> (95 + rankBonus) to "feed_description"
                epTitleFull != null -> (85 + rankBonus) to "rss_episode_title"
                epDescFull != null -> (75 + rankBonus) to "rss_episode_description"
                containsTerm(feed.author, lastName) -> (65 + rankBonus) to "feed_author_lastname"
                containsTerm(feed.feedTitle, lastName) -> (55 + rankBonus) to "feed_title_lastname"
                feedDescLast -> (45 + rankBonus) to "feed_description_lastname"
                epTitleLast != null -> (35 + rankBonus) to "rss_episode_title_lastname"
                epDescLast != null -> (25 + rankBonus) to "rss_episode_desc_lastname"
                else -> 0 to candidate.matchReason
            }

            val finalScore = maxOf(candidate.initialScore, feedScore)
            val finalReason = if (feedScore > candidate.initialScore) feedReason else candidate.matchReason
            val matchedRssEp = epTitleFull ?: epDescFull ?: epTitleLast ?: epDescLast
            val feedMentionsHost = feedAuthorOrTitleFull || feedDescFull || feedAuthorOrTitleLast || feedDescLast
            val feedVerifiedHost = feedMentionsHost || matchedRssEp != null
            val feedTitleClean = feed.feedTitle.ifBlank { candidate.collectionName }

            // Choose episode URL following Spec #2
            val chosenRssEp: RssEpisodeItem?
            val useDirectEpisode: Boolean
            when {
                matchedRssEp != null -> {
                    chosenRssEp = matchedRssEp
                    useDirectEpisode = false
                }
                isHttpUrl(candidate.directEpisodeUrl) && candidate.hasDirectEpisodeMatch -> {
                    chosenRssEp = null
                    useDirectEpisode = true
                }
                feedMentionsHost || candidate.isOwnShow -> {
                    chosenRssEp = feed.episodes.first()
                    useDirectEpisode = false
                }
                isHttpUrl(candidate.directEpisodeUrl) -> {
                    chosenRssEp = null
                    useDirectEpisode = true
                }
                else -> {
                    chosenRssEp = feed.episodes.first()
                    useDirectEpisode = false
                }
            }

            if (useDirectEpisode) {
                val epTitle = candidate.directEpisodeTitle.ifBlank { feedTitleClean }
                return EvaluatedFeedCandidate(
                    candidate = candidate,
                    finalScore = finalScore,
                    matchReason = finalReason,
                    episodeUrl = candidate.directEpisodeUrl,
                    episodeTitle = "$feedTitleClean — $epTitle".take(90),
                    episodeLengthBytes = 0L,
                    showNote = candidate.directEpisodeDescription.ifBlank { feed.description }.take(320),
                    feedTitle = feed.feedTitle,
                    feedDescription = feed.description,
                    feedVerifiedHost = feedVerifiedHost
                )
            }

            if (chosenRssEp != null && isHttpUrl(chosenRssEp.audioUrl)) {
                return EvaluatedFeedCandidate(
                    candidate = candidate,
                    finalScore = finalScore,
                    matchReason = finalReason,
                    episodeUrl = chosenRssEp.audioUrl,
                    episodeTitle = "$feedTitleClean — ${chosenRssEp.title}".take(90),
                    episodeLengthBytes = chosenRssEp.audioLengthBytes,
                    showNote = chosenRssEp.description.ifBlank { feed.description }.take(320),
                    feedTitle = feed.feedTitle,
                    feedDescription = feed.description,
                    feedVerifiedHost = feedVerifiedHost
                )
            }
        }

        if (isHttpUrl(candidate.directEpisodeUrl)) {
            return EvaluatedFeedCandidate(
                candidate = candidate,
                finalScore = candidate.initialScore,
                matchReason = candidate.matchReason,
                episodeUrl = candidate.directEpisodeUrl,
                episodeTitle = candidate.directEpisodeTitle.ifBlank { candidate.collectionName }.take(90),
                episodeLengthBytes = 0L,
                showNote = candidate.directEpisodeDescription.take(320),
                feedTitle = feed?.feedTitle.orEmpty(),
                feedDescription = feed?.description.orEmpty(),
                feedVerifiedHost = false
            )
        }

        return null
    }

    fun rankEvaluatedCandidates(evaluated: List<EvaluatedFeedCandidate>): List<EvaluatedFeedCandidate> =
        evaluated.sortedWith(
            compareByDescending<EvaluatedFeedCandidate> { it.finalScore }
                .thenByDescending { it.feedVerifiedHost }
                .thenByDescending { it.candidate.fromPodcastSearch }
        )

    private data class ScoredItunesItem(
        val score: Int,
        val reason: String,
        val isOwnShow: Boolean,
        val hasDirectEpisodeMatch: Boolean,
        val hasTextualMatch: Boolean
    )

    private fun scoreItunesItem(
        item: ItunesPodcastResult,
        fullName: String,
        lastName: String?,
        isShowResult: Boolean,
        rankBonus: Int
    ): ScoredItunesItem {
        val artistFull = containsTerm(item.artistName, fullName)
        val colFull = containsTerm(item.collectionName, fullName)
        val trackFull = containsTerm(item.trackName, fullName)
        val descFull = containsTerm(item.description, fullName)

        val artistLast = lastName != null && containsTerm(item.artistName, lastName)
        val colLast = lastName != null && containsTerm(item.collectionName, lastName)
        val trackLast = lastName != null && containsTerm(item.trackName, lastName)
        val descLast = lastName != null && containsTerm(item.description, lastName)

        val isOwnShow = artistFull || colFull || artistLast || colLast
        val hasDirectEpMatch = trackFull || descFull || trackLast || descLast

        val (base, reason, hasMatch) = when {
            artistFull -> Triple(120, "artist_name", true)
            colFull -> Triple(105, "collection_name", true)
            trackFull -> Triple(85, "episode_title", true)
            descFull -> Triple(75, "episode_description", true)
            artistLast -> Triple(65, "artist_lastname", true)
            colLast -> Triple(55, "collection_lastname", true)
            trackLast -> Triple(35, "episode_title_lastname", true)
            descLast -> Triple(25, "episode_desc_lastname", true)
            isShowResult -> Triple(12, "itunes_show_rank", false)
            else -> Triple(2, "itunes_episode_rank", false)
        }

        return ScoredItunesItem(
            score = base + rankBonus,
            reason = reason,
            isOwnShow = isOwnShow,
            hasDirectEpisodeMatch = hasDirectEpMatch,
            hasTextualMatch = hasMatch
        )
    }

    internal fun containsTerm(text: String, term: String?): Boolean {
        if (text.isBlank() || term.isNullOrBlank()) return false
        val normText = normalizeText(text)
        val normTerm = normalizeText(term)
        if (normText.isBlank() || normTerm.isBlank()) return false
        val regex = Regex("(?:^|[^a-z0-9])${Regex.escape(normTerm)}(?:$|[^a-z0-9])")
        return regex.containsMatchIn(normText)
    }

    internal fun normalizeText(raw: String): String =
        raw.replace('\u2019', '\'')
            .replace('\u2018', '\'')
            .lowercase()
            .replace(Regex("\\s+"), " ")
            .trim()

    private fun extractLastName(normFullName: String): String? {
        val tokens = normFullName.split(' ').filter { it.isNotBlank() }
        if (tokens.size < 2) return null
        val last = tokens.last()
        return if (last.length >= 3) last else null
    }

    internal fun isHttpUrl(url: String): Boolean =
        url.startsWith("https://", ignoreCase = true) || url.startsWith("http://", ignoreCase = true)
}

/**
 * Pure parser for podcast RSS 2.0 XML feeds (supports standard `<enclosure>`, `<itunes:duration>`,
 * `<itunes:summary>`, `<description>`, `<guid>`, `<pubDate>`).
 * Uses standard JDK XML DOM so it runs identically on Android and JVM unit tests.
 */
object RssFeedParser {

    fun parseRssXml(xml: String, feedUrl: String = "", maxEpisodes: Int = 25): RssFeedInfo {
        if (xml.isBlank()) return RssFeedInfo(feedTitle = "", feedUrl = feedUrl)
        val sanitized = sanitizeXml(xml)
        val doc = try {
            val factory = DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = false
                try {
                    setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
                } catch (_: Throwable) {
                }
                try {
                    setFeature("http://xml.org/sax/features/external-general-entities", false)
                } catch (_: Throwable) {
                }
                try {
                    setFeature("http://xml.org/sax/features/external-parameter-entities", false)
                } catch (_: Throwable) {
                }
            }
            val builder = factory.newDocumentBuilder()
            builder.parse(ByteArrayInputStream(sanitized.toByteArray(Charsets.UTF_8)))
        } catch (_: Exception) {
            return parseRssFallbackRegex(xml, feedUrl, maxEpisodes)
        }

        val channels = doc.getElementsByTagName("channel")
        val channelEl = if (channels.length > 0) channels.item(0) as? Element else doc.documentElement
        val feedTitle = channelEl?.let { directChildText(it, "title") }.orEmpty().trim()
        val feedAuthor = channelEl?.let { directChildText(it, "itunes:author") }.orEmpty().trim()
        val feedDesc = channelEl?.let {
            directChildText(it, "description").ifBlank { directChildText(it, "itunes:summary") }
        }.orEmpty().let(::stripHtml).take(1000)

        val itemNodes = doc.getElementsByTagName("item")
        val episodes = ArrayList<RssEpisodeItem>()
        for (i in 0 until itemNodes.length) {
            if (episodes.size >= maxEpisodes) break
            val item = itemNodes.item(i) as? Element ?: continue
            val enc = findFirstDirectChild(item, "enclosure")
            val audioUrl = enc?.getAttribute("url")?.trim().orEmpty()
            if (!audioUrl.startsWith("http://") && !audioUrl.startsWith("https://")) continue
            val audioType = enc?.getAttribute("type")?.trim().orEmpty()
            if (!isAudioEnclosure(audioType, audioUrl)) {
                continue
            }
            val audioLen = enc?.getAttribute("length")?.trim()?.toLongOrNull() ?: 0L
            val title = directChildText(item, "title").trim()
            val guid = directChildText(item, "guid").trim().ifBlank { audioUrl }
            val pubDate = directChildText(item, "pubDate").trim()
            val rawDesc = directChildText(item, "description")
                .ifBlank { directChildText(item, "itunes:summary") }
            val cleanDesc = stripHtml(rawDesc).take(500)
            val durStr = directChildText(item, "itunes:duration").trim()
            episodes.add(
                RssEpisodeItem(
                    title = title,
                    audioUrl = audioUrl,
                    audioType = audioType,
                    audioLengthBytes = audioLen,
                    description = cleanDesc,
                    pubDate = pubDate,
                    guid = guid,
                    durationSec = parseDurationSec(durStr)
                )
            )
        }

        return RssFeedInfo(
            feedTitle = feedTitle,
            feedUrl = feedUrl,
            description = feedDesc,
            author = feedAuthor,
            episodes = episodes
        )
    }

    internal fun parseDurationSec(raw: String): Int {
        if (raw.isBlank()) return 0
        raw.toIntOrNull()?.let { return it.coerceAtLeast(0) }
        val parts = raw.split(":").mapNotNull { it.trim().toIntOrNull() }
        return when (parts.size) {
            3 -> parts[0] * 3600 + parts[1] * 60 + parts[2]
            2 -> parts[0] * 60 + parts[1]
            1 -> parts[0]
            else -> 0
        }.coerceAtLeast(0)
    }

    private fun directChildText(parent: Element, tagName: String): String {
        val node = findFirstDirectChild(parent, tagName) ?: return ""
        return node.textContent?.trim().orEmpty()
    }

    private fun findFirstDirectChild(parent: Element, tagName: String): Element? {
        var child = parent.firstChild
        while (child != null) {
            if (child.nodeType == Node.ELEMENT_NODE && child.nodeName.equals(tagName, ignoreCase = true)) {
                return child as Element
            }
            child = child.nextSibling
        }
        return null
    }

    private fun sanitizeXml(raw: String): String {
        val trimmed = raw.trimStart('\uFEFF', ' ', '\t', '\r', '\n')
        // Escape bare ampersands that break strict XML parsers on messy podcast feeds
        return trimmed.replace(Regex("&(?!(amp|lt|gt|quot|apos|#\\d+|#x[0-9a-fA-F]+);)"), "&amp;")
    }

    private fun stripHtml(raw: String): String =
        raw.replace(Regex("<[^>]+>"), " ")
            .replace("&nbsp;", " ")
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace(Regex("\\s+"), " ")
            .trim()

    internal fun isAudioEnclosure(audioType: String, audioUrl: String): Boolean {
        val mime = audioType.substringBefore(';').trim().lowercase()
        val path = try {
            URI(audioUrl).path.orEmpty().lowercase()
        } catch (_: Exception) {
            audioUrl.substringBefore('?').lowercase()
        }
        val nonAudioExts = listOf(
            ".mp4", ".mp4v", ".m4v", ".mov", ".webm", ".mkv", ".avi", ".wmv", ".flv",
            ".jpg", ".jpeg", ".png", ".gif", ".pdf", ".html", ".htm"
        )
        if (mime.isNotEmpty()) {
            if (mime.startsWith("video/") || mime.startsWith("image/") || mime.startsWith("text/")) {
                return false
            }
            if (mime.startsWith("audio/")) return true
            if (mime == "application/ogg") return true
            if (mime == "application/octet-stream") {
                return nonAudioExts.none { path.endsWith(it) }
            }
            return false
        }
        return nonAudioExts.none { path.endsWith(it) }
    }

    private fun parseRssFallbackRegex(xml: String, feedUrl: String, maxEpisodes: Int): RssFeedInfo {
        val titleMatch = Regex("<channel>.*?<title>(?:<!\\[CDATA\\[)?(.*?)(?:\\]\\]>)?<\\/title>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
            .find(xml)
        val feedTitle = titleMatch?.groupValues?.getOrNull(1)?.trim().orEmpty()
        val channelHeader = xml.substringBefore("<item")
        val descMatch = Regex("<description>(?:<!\\[CDATA\\[)?(.*?)(?:\\]\\]>)?<\\/description>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
            .find(channelHeader)
        val feedDesc = descMatch?.groupValues?.getOrNull(1)?.let(::stripHtml)?.take(1000).orEmpty()
        val authorMatch = Regex("<itunes:author>(?:<!\\[CDATA\\[)?(.*?)(?:\\]\\]>)?<\\/itunes:author>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
            .find(channelHeader)
        val feedAuthor = authorMatch?.groupValues?.getOrNull(1)?.trim().orEmpty()
        val itemRegex = Regex("<item\\b[^>]*>(.*?)</item>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
        val encTagRegex = Regex("<enclosure\\b([^>]*)/?>", RegexOption.IGNORE_CASE)
        val urlAttrRegex = Regex("url=[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE)
        val typeAttrRegex = Regex("type=[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE)
        val epTitleRegex = Regex("<title>(?:<!\\[CDATA\\[)?(.*?)(?:\\]\\]>)?<\\/title>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
        val episodes = mutableListOf<RssEpisodeItem>()
        for (m in itemRegex.findAll(xml)) {
            if (episodes.size >= maxEpisodes) break
            val block = m.groupValues[1]
            val encAttrs = encTagRegex.find(block)?.groupValues?.getOrNull(1) ?: continue
            val url = urlAttrRegex.find(encAttrs)?.groupValues?.getOrNull(1)?.trim() ?: continue
            if (!url.startsWith("http://") && !url.startsWith("https://")) continue
            val audioType = typeAttrRegex.find(encAttrs)?.groupValues?.getOrNull(1)?.trim().orEmpty()
            if (!isAudioEnclosure(audioType, url)) continue
            val epTitle = epTitleRegex.find(block)?.groupValues?.getOrNull(1)?.trim().orEmpty()
            episodes.add(RssEpisodeItem(title = epTitle, audioUrl = url, audioType = audioType, guid = url))
        }
        return RssFeedInfo(
            feedTitle = feedTitle,
            feedUrl = feedUrl,
            description = feedDesc,
            author = feedAuthor,
            episodes = episodes
        )
    }
}

/**
 * Stage 1 RSS-first waterfall harvester:
 *   1. Verified catalog / local cache (when allowed)
 *   2. iTunes Search API (podcast shows + interview episodes) -> RSS feed parse -> HTTP Range slices (first + middle)
 *   3. Wikimedia Commons & Internet Archive fallback via existing OnlineVoiceFinder
 *
 * Collects clips from >=3 independent sources whenever possible so speaker verification can
 * perform cross-source speaker intersection.
 */
class RssFirstSampleHarvester(
    private val context: Context,
    private val voiceCatalogRepo: VoiceCatalogRepository,
    private val onlineVoiceFinder: OnlineVoiceFinder,
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()
) : SampleHarvester {

    private val userAgent = "DebateCastApp/2.0.1 (https://github.com/ariel6162/debatecast; personal-use)"

    private data class SliceDownloadOutcome(
        val success: Boolean,
        val bytesWritten: Long = 0L,
        val honoredRange: Boolean = true
    )

    companion object {
        internal const val SLICE_SIZE_BYTES = 460_000L
        internal const val MAX_TOTAL_HARVEST_BYTES = 12_000_000L
        private const val MAX_CANDIDATES_TO_INSPECT = 10

        internal fun computeRangeSlices(contentLength: Long): List<Pair<Long, Long>> {
            val sliceSize = SLICE_SIZE_BYTES // ~28s of 128kbps MP3
            val minTailBytes = 120_000L
            return when {
                contentLength > 6_000_000L -> {
                    val earlyStart = (contentLength * 0.06).toLong().coerceIn(200_000L, 1_200_000L)
                    val midStart = (contentLength * 0.35).toLong()
                        .coerceAtLeast(earlyStart + sliceSize + 100_000L)
                    val lateStart = (contentLength * 0.65).toLong()
                        .coerceAtLeast(midStart + sliceSize + 100_000L)
                    listOf(earlyStart, midStart, lateStart).mapNotNull { start ->
                        if (start + minTailBytes >= contentLength) {
                            null
                        } else {
                            start to minOf(start + sliceSize, contentLength - 1)
                        }
                    }
                }
                contentLength > 2_400_000L -> {
                    val earlyStart = (contentLength * 0.08).toLong().coerceAtLeast(160_000L)
                    val midStart = (contentLength * 0.50).toLong()
                        .coerceAtLeast(earlyStart + sliceSize + 80_000L)
                    listOf(earlyStart, midStart).mapNotNull { start ->
                        if (start + minTailBytes >= contentLength) {
                            null
                        } else {
                            start to minOf(start + sliceSize, contentLength - 1)
                        }
                    }
                }
                contentLength > 1_200_000L -> {
                    val start = 160_000L
                    listOf(start to minOf(start + sliceSize, contentLength - 1))
                }
                contentLength > 0L -> {
                    listOf(0L to minOf(sliceSize, contentLength - 1))
                }
                else -> {
                    // Unknown content-length: try early, mid, and deeper offsets to skip intro ads/music
                    listOf(
                        240_000L to (240_000L + sliceSize),
                        1_800_000L to (1_800_000L + sliceSize),
                        4_000_000L to (4_000_000L + sliceSize)
                    )
                }
            }
        }
    }

    override suspend fun harvestSamples(
        hostName: String,
        wikidataQid: String?,
        targetSourceCount: Int,
        allowCatalogShortCircuit: Boolean,
        onStatus: (String) -> Unit
    ): HarvestResult = withContext(Dispatchers.IO) {
        val cleanName = hostName.trim()
        val hostKey = HostKeyUtil.hostKeyFor(wikidataQid, cleanName)
        val harvestDir = File(context.cacheDir, "harvest/$hostKey").apply {
            if (exists()) deleteRecursively()
            mkdirs()
        }

        val collected = mutableListOf<HarvestedRawSample>()
        val seenIndependentSources = LinkedHashSet<String>()
        val rssFeedUrls = LinkedHashSet<String>()
        val showNotes = LinkedHashSet<String>()
        val warnings = mutableListOf<String>()

        var totalBytesDownloaded = 0L
        var candidatesTried = 0
        var rssFeedsParsed = 0
        var fallbackCandidatesTried = 0

        // 1. Catalogue / Cache check
        if (allowCatalogShortCircuit) {
            val normTarget = HostKeyUtil.normalizeName(cleanName)
            val catalogHit = voiceCatalogRepo.figures.value.firstOrNull { fig ->
                fig.verified && (
                    HostKeyUtil.normalizeName(fig.displayName) == normTarget ||
                        HostKeyUtil.normalizeName(fig.wikipediaTitle) == normTarget
                    )
            }
            if (catalogHit != null) {
                onStatus("Found verified catalog voice for ${catalogHit.displayName}...")
                val wavRes = voiceCatalogRepo.ensureVoiceReference(catalogHit) { onStatus(it) }
                wavRes.onSuccess { wavFile ->
                    val copy = File(harvestDir, "catalog_${catalogHit.id}.wav")
                    wavFile.copyTo(copy, overwrite = true)
                    val srcId = "catalog:${catalogHit.id}"
                    seenIndependentSources.add(srcId)
                    collected.add(
                        HarvestedRawSample(
                            sourceId = srcId,
                            sourceKind = SampleSourceKind.CATALOG_CACHE,
                            sourceTitle = "Verified Catalog: ${catalogHit.displayName}",
                            sourceUrl = catalogHit.audioUrl,
                            localFile = copy,
                            byteStart = catalogHit.byteStart,
                            byteEnd = catalogHit.byteEnd,
                            trimStartSec = catalogHit.trimStartSec,
                            trimEndSec = catalogHit.trimEndSec,
                            sampleTranscript = catalogHit.sampleTranscript,
                            isPreVerifiedCatalog = true
                        )
                    )
                    return@withContext HarvestResult(
                        samples = collected,
                        rssFeedUrls = emptyList(),
                        showNotesSnippets = emptyList(),
                        warnings = emptyList(),
                        diagnostics = HarvestDiagnostics(
                            candidatesFound = 1,
                            candidatesTried = 1,
                            sourcesDownloaded = 1,
                            slicesDownloaded = 1,
                            totalBytesDownloaded = copy.length()
                        )
                    )
                }.onFailure { err ->
                    warnings.add("Catalog clip failed (${err.message}); falling back to RSS harvest.")
                }
            }
        }

        // 2. RSS-first waterfall via iTunes Search API (trust relevance ranking + score matches)
        onStatus("Searching podcast RSS feeds for $cleanName...")
        val podcastShows = queryItunes(cleanName, entity = "podcast", limit = 10)
        val directEpisodes = queryItunes(cleanName, entity = "podcastEpisode", limit = 15)
        val interviewEpisodes = queryItunes("$cleanName interview", entity = "podcastEpisode", limit = 15)

        val initialCandidates = HarvestCandidateSelector.buildInitialCandidates(
            hostName = cleanName,
            podcastShows = podcastShows,
            directEpisodes = directEpisodes,
            interviewEpisodes = interviewEpisodes
        )

        AppLogger.i(
            "SampleHarvester",
            "iTunes search for '$cleanName': ${podcastShows.size} shows, " +
                "${directEpisodes.size} direct episodes, ${interviewEpisodes.size} interview episodes -> " +
                "${initialCandidates.size} deduplicated candidates"
        )

        val desiredSources = targetSourceCount.coerceAtLeast(3)

        // Inspect RSS feeds for top candidates so shows mentioning host in feed/episode descriptions
        // are promoted ahead of unconfirmed iTunes-rank fallbacks before downloading audio.
        val evaluatedCandidates = mutableListOf<EvaluatedFeedCandidate>()
        var confirmedCount = 0

        for (cand in initialCandidates.take(MAX_CANDIDATES_TO_INSPECT)) {
            if (!cand.hasTextualMatch && confirmedCount >= desiredSources + 2) {
                break
            }
            var parsedFeed: RssFeedInfo? = null
            if (cand.feedUrl.isNotBlank()) {
                onStatus("Parsing RSS feed: ${cand.collectionName.take(36)}...")
                val rssXml = fetchBoundedText(cand.feedUrl, maxBytes = 512 * 1024)
                if (rssXml != null) {
                    val feed = RssFeedParser.parseRssXml(rssXml, cand.feedUrl, maxEpisodes = 20)
                    if (feed.episodes.isNotEmpty()) {
                        parsedFeed = feed
                        rssFeedsParsed++
                        rssFeedUrls.add(cand.feedUrl)
                        if (feed.description.isNotBlank()) {
                            showNotes.add("${feed.feedTitle}: ${feed.description}".take(320))
                        }
                    }
                }
            }
            val evaluated = HarvestCandidateSelector.evaluateFeedForHost(cand, parsedFeed, cleanName)
            if (evaluated != null) {
                evaluatedCandidates.add(evaluated)
                if (cand.hasTextualMatch || evaluated.feedVerifiedHost) {
                    confirmedCount++
                }
            }
        }

        val rankedEvaluated = HarvestCandidateSelector.rankEvaluatedCandidates(evaluatedCandidates)
        var sliceCounter = 0

        for (evalCand in rankedEvaluated) {
            if (seenIndependentSources.size >= desiredSources + 1) break
            if (totalBytesDownloaded >= MAX_TOTAL_HARVEST_BYTES) break
            val cand = evalCand.candidate
            if (cand.independentGroupKey in seenIndependentSources) continue

            val episodeUrl = evalCand.episodeUrl
            if (!HarvestCandidateSelector.isHttpUrl(episodeUrl)) continue

            candidatesTried++
            if (evalCand.showNote.isNotBlank()) {
                showNotes.add(evalCand.showNote)
            }

            val headLen = headContentLength(episodeUrl) ?: evalCand.episodeLengthBytes
            if (headLen in 1L..50_000L) continue

            // Download up to 3 bounded HTTP Range slices (early ~6%, mid ~35%, late ~65%)
            val slices = computeRangeSlices(headLen)
            var gotAnyFromThisSource = false
            for ((sIdx, range) in slices.withIndex()) {
                if (totalBytesDownloaded >= MAX_TOTAL_HARVEST_BYTES) break
                sliceCounter++
                val outFile = File(harvestDir, "rss_${sliceCounter}_${sIdx}.audio")
                onStatus("Downloading RSS slice (${seenIndependentSources.size + 1}/$desiredSources): ${cand.collectionName.take(28)}...")
                val res = downloadRangeSlice(
                    url = episodeUrl,
                    byteStart = range.first,
                    byteEnd = range.second,
                    outFile = outFile
                )
                if (res.success) {
                    gotAnyFromThisSource = true
                    totalBytesDownloaded += res.bytesWritten
                    collected.add(
                        HarvestedRawSample(
                            sourceId = cand.independentGroupKey,
                            sourceKind = SampleSourceKind.PODCAST_RSS,
                            sourceTitle = evalCand.episodeTitle,
                            sourceUrl = episodeUrl,
                            feedUrl = cand.feedUrl.ifBlank { null },
                            localFile = outFile,
                            byteStart = range.first,
                            byteEnd = range.second,
                            showNoteSnippet = evalCand.showNote
                        )
                    )
                    // If server ignored Range (HTTP 200 from byte 0), don't redownload identical bytes
                    if (!res.honoredRange) break
                } else if (headLen <= 0L && sIdx == 0) {
                    // Fallback to byte 0 if unknown-length episode rejected offset Range request
                    val fbRes = downloadRangeSlice(
                        url = episodeUrl,
                        byteStart = 0L,
                        byteEnd = SLICE_SIZE_BYTES,
                        outFile = outFile
                    )
                    if (fbRes.success) {
                        gotAnyFromThisSource = true
                        totalBytesDownloaded += fbRes.bytesWritten
                        collected.add(
                            HarvestedRawSample(
                                sourceId = cand.independentGroupKey,
                                sourceKind = SampleSourceKind.PODCAST_RSS,
                                sourceTitle = evalCand.episodeTitle,
                                sourceUrl = episodeUrl,
                                feedUrl = cand.feedUrl.ifBlank { null },
                                localFile = outFile,
                                byteStart = 0L,
                                byteEnd = SLICE_SIZE_BYTES,
                                showNoteSnippet = evalCand.showNote
                            )
                        )
                        if (!fbRes.honoredRange) break
                    }
                }
            }
            if (gotAnyFromThisSource) {
                seenIndependentSources.add(cand.independentGroupKey)
                AppLogger.i(
                    "SampleHarvester",
                    "Accepted RSS source '${cand.collectionName}' (reason=${evalCand.matchReason}, score=${evalCand.finalScore})"
                )
            }
        }

        // 3. Fallback to Wikimedia Commons & Internet Archive if we still have < targetSourceCount independent sources
        if (seenIndependentSources.size < desiredSources && totalBytesDownloaded < MAX_TOTAL_HARVEST_BYTES) {
            onStatus("Searching Wikimedia Commons for additional samples of $cleanName...")
            val wikiCandidates = onlineVoiceFinder.searchWikimediaSpeechCandidates(cleanName, limit = 3)
            for ((idx, pair) in wikiCandidates.withIndex()) {
                if (seenIndependentSources.size >= desiredSources) break
                if (totalBytesDownloaded >= MAX_TOTAL_HARVEST_BYTES) break
                val (url, note) = pair
                val srcId = "wikimedia:${shortHash(url)}"
                if (srcId in seenIndependentSources) continue
                fallbackCandidatesTried++
                candidatesTried++
                val outFile = File(harvestDir, "wiki_${idx}.audio")
                val res = downloadRangeSlice(url, byteStart = 0L, byteEnd = 1_200_000L, outFile = outFile)
                if (res.success) {
                    totalBytesDownloaded += res.bytesWritten
                    seenIndependentSources.add(srcId)
                    collected.add(
                        HarvestedRawSample(
                            sourceId = srcId,
                            sourceKind = SampleSourceKind.WIKIMEDIA,
                            sourceTitle = note,
                            sourceUrl = url,
                            localFile = outFile,
                            byteStart = 0L,
                            byteEnd = 1_200_000L,
                            trimStartSec = 5f
                        )
                    )
                }
            }
        }

        if (seenIndependentSources.size < desiredSources && totalBytesDownloaded < MAX_TOTAL_HARVEST_BYTES) {
            onStatus("Searching Internet Archive for additional samples of $cleanName...")
            val archiveCandidates = onlineVoiceFinder.searchInternetArchiveCandidates(cleanName, limit = 3)
            for ((idx, pair) in archiveCandidates.withIndex()) {
                if (seenIndependentSources.size >= desiredSources) break
                if (totalBytesDownloaded >= MAX_TOTAL_HARVEST_BYTES) break
                val (url, note) = pair
                val srcId = "archive:${shortHash(url)}"
                if (srcId in seenIndependentSources) continue
                fallbackCandidatesTried++
                candidatesTried++
                val outFile = File(harvestDir, "archive_${idx}.audio")
                val res = downloadRangeSlice(url, byteStart = 200_000L, byteEnd = 850_000L, outFile = outFile)
                if (res.success) {
                    totalBytesDownloaded += res.bytesWritten
                    seenIndependentSources.add(srcId)
                    collected.add(
                        HarvestedRawSample(
                            sourceId = srcId,
                            sourceKind = SampleSourceKind.INTERNET_ARCHIVE,
                            sourceTitle = note,
                            sourceUrl = url,
                            localFile = outFile,
                            byteStart = 200_000L,
                            byteEnd = 850_000L
                        )
                    )
                }
            }
        }

        if (seenIndependentSources.size < 2) {
            warnings.add("Found only ${seenIndependentSources.size} independent audio source(s) for $cleanName.")
        }
        val diagnostics = HarvestDiagnostics(
            itunesShowResults = podcastShows.size,
            itunesEpisodeResults = directEpisodes.size + interviewEpisodes.size,
            candidatesFound = initialCandidates.size,
            candidatesTried = candidatesTried,
            rssFeedsParsed = rssFeedsParsed,
            sourcesDownloaded = seenIndependentSources.size,
            slicesDownloaded = collected.size,
            totalBytesDownloaded = totalBytesDownloaded,
            fallbackCandidatesTried = fallbackCandidatesTried
        )
        AppLogger.i(
            "SampleHarvester",
            "Harvested ${collected.size} raw slices (${totalBytesDownloaded / 1024} KB) from " +
                "${seenIndependentSources.size} independent sources for '$cleanName' " +
                "(candidates=${initialCandidates.size}, tried=$candidatesTried, rssParsed=$rssFeedsParsed)"
        )

        HarvestResult(
            samples = collected,
            rssFeedUrls = rssFeedUrls.toList(),
            showNotesSnippets = showNotes.toList().take(8),
            warnings = warnings,
            diagnostics = diagnostics
        )
    }

    private fun queryItunes(term: String, entity: String, limit: Int): List<ItunesPodcastResult> {
        val encoded = URLEncoder.encode(term, "UTF-8")
        val url = "https://itunes.apple.com/search?media=podcast&entity=$entity&term=$encoded&limit=$limit"
        val body = fetchBoundedText(url, maxBytes = 256 * 1024) ?: return emptyList()
        return ItunesSearchParser.parsePodcastSearchJson(body)
    }

    private fun headContentLength(url: String): Long? {
        return try {
            val req = Request.Builder()
                .url(url)
                .head()
                .header("User-Agent", userAgent)
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val ctype = resp.header("Content-Type").orEmpty()
                if (ctype.startsWith("text/", ignoreCase = true)) return null
                resp.header("Content-Length")?.toLongOrNull() ?: 0L
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun fetchBoundedText(url: String, maxBytes: Int): String? {
        return try {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", userAgent)
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val stream = resp.body?.byteStream() ?: return null
                val buf = ByteArray(16384)
                val out = java.io.ByteArrayOutputStream()
                var total = 0
                while (total < maxBytes) {
                    val read = stream.read(buf, 0, minOf(buf.size, maxBytes - total))
                    if (read == -1) break
                    out.write(buf, 0, read)
                    total += read
                }
                out.toString(Charsets.UTF_8.name())
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun downloadRangeSlice(
        url: String,
        byteStart: Long,
        byteEnd: Long,
        outFile: File
    ): SliceDownloadOutcome {
        return try {
            val useRange = byteEnd > byteStart
            val reqBuilder = Request.Builder()
                .url(url)
                .header("User-Agent", userAgent)
            if (useRange) {
                reqBuilder.header("Range", "bytes=$byteStart-$byteEnd")
            }
            var honoredRange = true
            httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful && resp.code != 206) return SliceDownloadOutcome(false)
                val ctype = resp.header("Content-Type").orEmpty()
                if (ctype.startsWith("text/", ignoreCase = true)) return SliceDownloadOutcome(false)
                if (useRange && byteStart > 0L && resp.code == 200) {
                    honoredRange = false
                }
                val body = resp.body ?: return SliceDownloadOutcome(false)
                val cap = if (useRange) (byteEnd - byteStart + 65536L) else 2_000_000L
                FileOutputStream(outFile).use { fos ->
                    val buf = ByteArray(32768)
                    var written = 0L
                    body.byteStream().use { input ->
                        while (written < cap) {
                            val n = input.read(buf)
                            if (n == -1) break
                            fos.write(buf, 0, n)
                            written += n
                        }
                    }
                }
            }
            if (!outFile.exists() || outFile.length() < 24_000L) {
                outFile.delete()
                return SliceDownloadOutcome(false)
            }
            if (useRange && isLikelyMp3(url, outFile)) {
                alignToFirstMp3FrameSync(outFile)
            }
            SliceDownloadOutcome(
                success = true,
                bytesWritten = outFile.length(),
                honoredRange = honoredRange
            )
        } catch (_: Exception) {
            outFile.delete()
            SliceDownloadOutcome(false)
        }
    }

    private fun isLikelyMp3(url: String, file: File): Boolean {
        val path = try { URI(url).path.orEmpty().lowercase() } catch (_: Exception) { url.lowercase() }
        if (path.endsWith(".mp3") || path.contains(".mp3")) return true
        val head = ByteArray(4)
        return try {
            file.inputStream().use { it.read(head) }
            // Not RIFF/OggS/fLaC/MP4 ftyp
            val s = String(head, Charsets.ISO_8859_1)
            s != "RIFF" && s != "OggS" && s != "fLaC"
        } catch (_: Exception) {
            false
        }
    }

    private fun alignToFirstMp3FrameSync(file: File) {
        val bytes = file.readBytes()
        if (bytes.size < 4096) return
        if (bytes[0] == 'I'.code.toByte() && bytes[1] == 'D'.code.toByte() && bytes[2] == '3'.code.toByte()) {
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

    private fun shortHash(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray())
        return digest.take(6).joinToString("") { "%02x".format(it) }
    }
}
