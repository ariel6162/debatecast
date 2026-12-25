package com.debatecast.app.data

import android.content.Context
import com.debatecast.app.model.HostKeyUtil
import com.debatecast.app.model.SampleSourceKind
import com.debatecast.app.util.AppLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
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

data class HarvestResult(
    val samples: List<HarvestedRawSample>,
    val rssFeedUrls: List<String> = emptyList(),
    val showNotesSnippets: List<String> = emptyList(),
    val warnings: List<String> = emptyList()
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
            val colId = obj["collectionId"]?.jsonPrimitive?.content?.trim().orEmpty()
            val colName = obj["collectionName"]?.jsonPrimitive?.content?.trim().orEmpty()
            val artist = obj["artistName"]?.jsonPrimitive?.content?.trim().orEmpty()
            val feedUrl = obj["feedUrl"]?.jsonPrimitive?.content?.trim().orEmpty()
            val episodeUrl = obj["episodeUrl"]?.jsonPrimitive?.content?.trim().orEmpty()
            val trackName = obj["trackName"]?.jsonPrimitive?.content?.trim().orEmpty()
            val releaseDate = obj["releaseDate"]?.jsonPrimitive?.content?.trim().orEmpty()
            val genre = obj["primaryGenreName"]?.jsonPrimitive?.content?.trim().orEmpty()
            if (feedUrl.isBlank() && episodeUrl.isBlank()) continue
            out.add(
                ItunesPodcastResult(
                    collectionId = colId.ifBlank { feedUrl.hashCode().toString() },
                    collectionName = colName.ifBlank { trackName },
                    artistName = artist,
                    feedUrl = feedUrl,
                    episodeUrl = episodeUrl,
                    trackName = trackName,
                    releaseDate = releaseDate,
                    primaryGenreName = genre
                )
            )
        }
        return out
    }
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
        val feedDesc = channelEl?.let {
            directChildText(it, "description").ifBlank { directChildText(it, "itunes:summary") }
        }.orEmpty().let(::stripHtml).take(400)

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
        return RssFeedInfo(feedTitle = feedTitle, feedUrl = feedUrl, episodes = episodes)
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

    private val userAgent = "DebateCastApp/2.0 (https://github.com/ariel6162/debatecast; personal-use)"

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
                        warnings = emptyList()
                    )
                }.onFailure { err ->
                    warnings.add("Catalog clip failed (${err.message}); falling back to RSS harvest.")
                }
            }
        }

        // 2. RSS-first waterfall via iTunes Search API
        onStatus("Searching podcast RSS feeds for $cleanName...")
        val podcastShows = queryItunes(cleanName, entity = "podcast", limit = 6)
        val interviewEpisodes = queryItunes("$cleanName interview", entity = "podcastEpisode", limit = 10)

        // Prioritize candidate feeds: first shows/episodes with distinct collectionIds
        data class FeedCandidate(
            val independentGroupKey: String,
            val collectionName: String,
            val feedUrl: String,
            val directEpisodeUrl: String,
            val directEpisodeTitle: String,
            val isOwnShow: Boolean
        )

        val lowName = cleanName.lowercase()
        val lastName = cleanName.split(Regex("\\s+")).last().lowercase()
        val candidates = LinkedHashMap<String, FeedCandidate>()

        for (p in podcastShows) {
            val matches = p.collectionName.lowercase().contains(lowName) ||
                p.artistName.lowercase().contains(lowName) ||
                p.collectionName.lowercase().contains(lastName)
            if (!matches || p.feedUrl.isBlank()) continue
            val groupKey = "rss_show:${p.collectionId}"
            candidates.putIfAbsent(
                groupKey,
                FeedCandidate(
                    independentGroupKey = groupKey,
                    collectionName = p.collectionName,
                    feedUrl = p.feedUrl,
                    directEpisodeUrl = "",
                    directEpisodeTitle = "",
                    isOwnShow = true
                )
            )
        }

        for (ep in interviewEpisodes) {
            val matches = ep.trackName.lowercase().contains(lowName) ||
                ep.collectionName.lowercase().contains(lowName) ||
                ep.artistName.lowercase().contains(lowName)
            if (!matches) continue
            val groupKey = "rss_show:${ep.collectionId}"
            candidates.putIfAbsent(
                groupKey,
                FeedCandidate(
                    independentGroupKey = groupKey,
                    collectionName = ep.collectionName.ifBlank { ep.trackName },
                    feedUrl = ep.feedUrl,
                    directEpisodeUrl = ep.episodeUrl,
                    directEpisodeTitle = ep.trackName,
                    isOwnShow = ep.artistName.lowercase().contains(lowName)
                )
            )
        }

        val desiredSources = targetSourceCount.coerceAtLeast(3)
        var sliceCounter = 0

        for (cand in candidates.values) {
            if (seenIndependentSources.size >= desiredSources + 1) break
            if (cand.independentGroupKey in seenIndependentSources) continue

            var episodeUrl = ""
            var episodeTitle = cand.directEpisodeTitle.ifBlank { cand.collectionName }
            var episodeLen = 0L
            var showNote = ""

            if (cand.feedUrl.isNotBlank()) {
                onStatus("Parsing RSS feed: ${cand.collectionName.take(36)}...")
                val rssXml = fetchBoundedText(cand.feedUrl, maxBytes = 512 * 1024)
                if (rssXml != null) {
                    val feed = RssFeedParser.parseRssXml(rssXml, cand.feedUrl, maxEpisodes = 20)
                    if (feed.episodes.isNotEmpty()) {
                        rssFeedUrls.add(cand.feedUrl)
                        if (feed.description.isNotBlank()) {
                            showNotes.add("${feed.feedTitle}: ${feed.description}".take(320))
                        }
                        val bestEp = feed.episodes.firstOrNull { ep ->
                            ep.title.lowercase().contains(lowName) || ep.description.lowercase().contains(lowName)
                        } ?: if (cand.isOwnShow) feed.episodes.first() else null

                        if (bestEp != null) {
                            episodeUrl = bestEp.audioUrl
                            episodeTitle = "${feed.feedTitle.ifBlank { cand.collectionName }} — ${bestEp.title}".take(90)
                            episodeLen = bestEp.audioLengthBytes
                            showNote = bestEp.description.take(320)
                            if (showNote.isNotBlank()) showNotes.add(showNote)
                        }
                    }
                }
            }

            if (episodeUrl.isBlank() && cand.directEpisodeUrl.startsWith("https://")) {
                episodeUrl = cand.directEpisodeUrl
            }
            if (!episodeUrl.startsWith("https://") && !episodeUrl.startsWith("http://")) continue

            val headLen = headContentLength(episodeUrl) ?: episodeLen
            if (headLen in 1L..50_000L) continue

            // Download HTTP Range slices: first speech window + middle segment window
            val slices = computeRangeSlices(headLen)
            var gotAnyFromThisSource = false
            for ((sIdx, range) in slices.withIndex()) {
                sliceCounter++
                val outFile = File(harvestDir, "rss_${sliceCounter}_${sIdx}.audio")
                onStatus("Downloading RSS slice (${seenIndependentSources.size + 1}/$desiredSources): ${cand.collectionName.take(28)}...")
                val ok = downloadRangeSlice(
                    url = episodeUrl,
                    byteStart = range.first,
                    byteEnd = range.second,
                    outFile = outFile
                )
                if (ok) {
                    gotAnyFromThisSource = true
                    collected.add(
                        HarvestedRawSample(
                            sourceId = cand.independentGroupKey,
                            sourceKind = SampleSourceKind.PODCAST_RSS,
                            sourceTitle = episodeTitle,
                            sourceUrl = episodeUrl,
                            feedUrl = cand.feedUrl.ifBlank { null },
                            localFile = outFile,
                            byteStart = range.first,
                            byteEnd = range.second,
                            showNoteSnippet = showNote
                        )
                    )
                }
            }
            if (gotAnyFromThisSource) {
                seenIndependentSources.add(cand.independentGroupKey)
            }
        }

        // 3. Fallback to Wikimedia Commons & Internet Archive if we still have < targetSourceCount independent sources
        if (seenIndependentSources.size < desiredSources) {
            onStatus("Searching Wikimedia Commons for additional samples of $cleanName...")
            val wikiCandidates = onlineVoiceFinder.searchWikimediaSpeechCandidates(cleanName, limit = 3)
            for ((idx, pair) in wikiCandidates.withIndex()) {
                if (seenIndependentSources.size >= desiredSources) break
                val (url, note) = pair
                val srcId = "wikimedia:${shortHash(url)}"
                if (srcId in seenIndependentSources) continue
                val outFile = File(harvestDir, "wiki_${idx}.audio")
                val ok = downloadRangeSlice(url, byteStart = 0L, byteEnd = 1_200_000L, outFile = outFile)
                if (ok) {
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

        if (seenIndependentSources.size < desiredSources) {
            onStatus("Searching Internet Archive for additional samples of $cleanName...")
            val archiveCandidates = onlineVoiceFinder.searchInternetArchiveCandidates(cleanName, limit = 3)
            for ((idx, pair) in archiveCandidates.withIndex()) {
                if (seenIndependentSources.size >= desiredSources) break
                val (url, note) = pair
                val srcId = "archive:${shortHash(url)}"
                if (srcId in seenIndependentSources) continue
                val outFile = File(harvestDir, "archive_${idx}.audio")
                val ok = downloadRangeSlice(url, byteStart = 200_000L, byteEnd = 850_000L, outFile = outFile)
                if (ok) {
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
        AppLogger.i(
            "SampleHarvester",
            "Harvested ${collected.size} raw slices from ${seenIndependentSources.size} independent sources for '$cleanName'"
        )

        HarvestResult(
            samples = collected,
            rssFeedUrls = rssFeedUrls.toList(),
            showNotesSnippets = showNotes.toList().take(8),
            warnings = warnings
        )
    }

    private fun queryItunes(term: String, entity: String, limit: Int): List<ItunesPodcastResult> {
        val encoded = URLEncoder.encode(term, "UTF-8")
        val url = "https://itunes.apple.com/search?media=podcast&entity=$entity&term=$encoded&limit=$limit"
        val body = fetchBoundedText(url, maxBytes = 256 * 1024) ?: return emptyList()
        return ItunesSearchParser.parsePodcastSearchJson(body)
    }

    private fun computeRangeSlices(contentLength: Long): List<Pair<Long, Long>> {
        val sliceSize = 460_000L // ~28s of 128kbps MP3
        return if (contentLength > 6_000_000L) {
            val firstStart = (contentLength * 0.06).toLong().coerceIn(200_000L, 1_200_000L)
            val midStart = (contentLength * 0.35).toLong().coerceAtLeast(firstStart + sliceSize + 100_000L)
            listOf(
                firstStart to (firstStart + sliceSize),
                midStart to (midStart + sliceSize)
            )
        } else if (contentLength > 1_200_000L) {
            val start = 160_000L
            listOf(start to (start + sliceSize).coerceAtMost(contentLength - 1))
        } else {
            listOf(0L to sliceSize)
        }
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
    ): Boolean {
        return try {
            val useRange = byteEnd > byteStart
            val reqBuilder = Request.Builder()
                .url(url)
                .header("User-Agent", userAgent)
            if (useRange) {
                reqBuilder.header("Range", "bytes=$byteStart-$byteEnd")
            }
            httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful && resp.code != 206) return false
                val ctype = resp.header("Content-Type").orEmpty()
                if (ctype.startsWith("text/", ignoreCase = true)) return false
                val body = resp.body ?: return false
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
                return false
            }
            if (useRange && isLikelyMp3(url, outFile)) {
                alignToFirstMp3FrameSync(outFile)
            }
            true
        } catch (_: Exception) {
            outFile.delete()
            false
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
