package com.debatecast.app.data

import com.debatecast.app.model.SourceFact
import com.debatecast.app.model.VoiceFigure
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

data class ResearchBundle(
    val sources: List<SourceFact>,
    val warnings: List<String>
)

/**
 * Fetches real, verifiable English sources for every chosen figure and topic
 * from Wikipedia, Wikiquote, and topic-specific encyclopedia/news searches.
 * Never fabricates quotes or facts.
 */
class SourceResearchService(
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val userAgent = "DebateCastApp/1.0 (https://github.com/ariel6162/debatecast; personal-use)"

    suspend fun researchDebate(
        speakers: List<VoiceFigure>,
        topic: String,
        onStatus: (String) -> Unit = {}
    ): ResearchBundle = withContext(Dispatchers.IO) {
        val allSources = mutableListOf<SourceFact>()
        val warnings = mutableListOf<String>()
        var counter = 1

        // 1. Gather concise factual background on the debate topic itself
        onStatus("Researching real sources on \"$topic\"...")
        val topicFacts = fetchWikipediaTopicContext(topic)
        for (fact in topicFacts.take(2)) {
            allSources.add(
                fact.copy(
                    id = "S$counter",
                    speakerId = "topic",
                    speakerName = "Topic Context"
                )
            )
            counter++
        }

        // 2. Gather real sources per speaker (Wikipedia bio/positions + topic-linked search + Wikiquote)
        for (speaker in speakers) {
            onStatus("Gathering real sources for ${speaker.displayName}...")
            val speakerSources = mutableListOf<SourceFact>()

            // A) Topic-specific Wikipedia search combining speaker + topic
            speakerSources.addAll(fetchSpeakerTopicWikipedia(speaker, topic))

            // B) Verified attributed quotes from Wikiquote (ranked by relevance to topic)
            speakerSources.addAll(fetchWikiquoteQuotes(speaker, topic))

            // C) Speaker's main Wikipedia biography/views summary (always ensures grounded baseline)
            fetchWikipediaSummary(speaker)?.let { speakerSources.add(it) }

            val deduplicated = speakerSources
                .distinctBy { it.excerpt.take(80).lowercase() }
                .take(5)

            if (deduplicated.isEmpty()) {
                warnings.add("Limited public sources found for ${speaker.displayName} on \"$topic\".")
            } else {
                val hasDirectTopicMatch = deduplicated.any { src ->
                    val keywords = extractKeywords(topic)
                    keywords.any { kw -> src.excerpt.lowercase().contains(kw) || src.title.lowercase().contains(kw) }
                }
                if (!hasDirectTopicMatch) {
                    warnings.add(
                        "${speaker.displayName} has few direct records on \"$topic\"; lines will rely on their documented general positions."
                    )
                }
                for (src in deduplicated) {
                    allSources.add(src.copy(id = "S$counter"))
                    counter++
                }
            }
        }

        ResearchBundle(sources = allSources, warnings = warnings)
    }

    private fun fetchWikipediaTopicContext(topic: String): List<SourceFact> {
        val results = mutableListOf<SourceFact>()
        val encoded = URLEncoder.encode(topic, "UTF-8")
        val url = "https://en.wikipedia.org/w/api.php?action=query&list=search&srsearch=$encoded&srlimit=2&format=json"
        val root = getJson(url) ?: return results
        val hits = root["query"]?.jsonObject?.get("search")?.jsonArray ?: return results
        for (hit in hits) {
            val title = hit.jsonObject["title"]?.jsonPrimitive?.content ?: continue
            val extract = fetchWikipediaPageExtract(title, maxChars = 650) ?: continue
            val pageUrl = "https://en.wikipedia.org/wiki/${URLEncoder.encode(title.replace(' ', '_'), "UTF-8")}"
            results.add(
                SourceFact(
                    id = "",
                    speakerId = "topic",
                    speakerName = "Topic Context",
                    sourceType = "Wikipedia",
                    title = title,
                    url = pageUrl,
                    excerpt = extract
                )
            )
        }
        return results
    }

    private fun fetchSpeakerTopicWikipedia(speaker: VoiceFigure, topic: String): List<SourceFact> {
        val results = mutableListOf<SourceFact>()
        val query = "${speaker.displayName} $topic"
        val encoded = URLEncoder.encode(query, "UTF-8")
        val url = "https://en.wikipedia.org/w/api.php?action=query&list=search&srsearch=$encoded&srlimit=3&format=json"
        val root = getJson(url) ?: return results
        val hits = root["query"]?.jsonObject?.get("search")?.jsonArray ?: return results

        val lastName = speaker.displayName.split(" ").last().lowercase()
        for (hit in hits) {
            val obj = hit.jsonObject
            val title = obj["title"]?.jsonPrimitive?.content ?: continue
            val snippet = stripHtml(obj["snippet"]?.jsonPrimitive?.content ?: "")
            if (snippet.length < 40) continue
            val combined = "$title $snippet".lowercase()
            if (!combined.contains(lastName) && !combined.contains(speaker.displayName.lowercase())) {
                continue
            }
            val pageUrl = "https://en.wikipedia.org/wiki/${URLEncoder.encode(title.replace(' ', '_'), "UTF-8")}"
            // Also pull a slightly richer paragraph from the page if title matches speaker
            val richExcerpt = if (title.lowercase().contains(lastName)) {
                fetchRelevantParagraph(title, topic) ?: snippet
            } else {
                snippet
            }
            results.add(
                SourceFact(
                    id = "",
                    speakerId = speaker.id,
                    speakerName = speaker.displayName,
                    sourceType = "Wikipedia",
                    title = title,
                    url = pageUrl,
                    excerpt = richExcerpt.take(550)
                )
            )
        }
        return results.take(2)
    }

    private fun fetchWikipediaSummary(speaker: VoiceFigure): SourceFact? {
        val title = speaker.wikipediaTitle.ifBlank { speaker.displayName }
        val encoded = URLEncoder.encode(title.replace(' ', '_'), "UTF-8")
        val url = "https://en.wikipedia.org/api/rest_v1/page/summary/$encoded"
        val root = getJson(url) ?: return null
        val extract = root["extract"]?.jsonPrimitive?.content?.trim() ?: return null
        if (extract.length < 40) return null
        val pageTitle = root["title"]?.jsonPrimitive?.content ?: title
        val pageUrl = root["content_urls"]?.jsonObject
            ?.get("desktop")?.jsonObject
            ?.get("page")?.jsonPrimitive?.content
            ?: "https://en.wikipedia.org/wiki/$encoded"
        return SourceFact(
            id = "",
            speakerId = speaker.id,
            speakerName = speaker.displayName,
            sourceType = "Wikipedia",
            title = pageTitle,
            url = pageUrl,
            excerpt = extract.take(600)
        )
    }

    private fun fetchRelevantParagraph(pageTitle: String, topic: String): String? {
        val extract = fetchWikipediaPageExtract(pageTitle, maxChars = 6000) ?: return null
        val keywords = extractKeywords(topic)
        val paragraphs = extract.split("\n").map { it.trim() }.filter { it.length >= 80 }
        val scored = paragraphs.map { p ->
            val low = p.lowercase()
            val score = keywords.count { kw -> low.contains(kw) }
            p to score
        }.sortedByDescending { it.second }
        return scored.firstOrNull { it.second > 0 }?.first?.take(550)
    }

    private fun fetchWikipediaPageExtract(title: String, maxChars: Int): String? {
        val encoded = URLEncoder.encode(title, "UTF-8")
        val url =
            "https://en.wikipedia.org/w/api.php?action=query&prop=extracts&explaintext=1&exchars=$maxChars&titles=$encoded&redirects=1&format=json"
        val root = getJson(url) ?: return null
        val pages = root["query"]?.jsonObject?.get("pages")?.jsonObject ?: return null
        val page = pages.values.firstOrNull()?.jsonObject ?: return null
        val text = page["extract"]?.jsonPrimitive?.content?.trim() ?: return null
        return text.ifBlank { null }
    }

    private fun fetchWikiquoteQuotes(speaker: VoiceFigure, topic: String): List<SourceFact> {
        val title = speaker.wikiquoteTitle.ifBlank { speaker.displayName }
        val encoded = URLEncoder.encode(title, "UTF-8")
        val url =
            "https://en.wikiquote.org/w/api.php?action=query&prop=extracts&explaintext=1&exchars=9000&titles=$encoded&redirects=1&format=json"
        val root = getJson(url) ?: return emptyList()
        val pages = root["query"]?.jsonObject?.get("pages")?.jsonObject ?: return emptyList()
        val page = pages.values.firstOrNull()?.jsonObject ?: return emptyList()
        if (page.containsKey("missing")) return emptyList()
        val raw = page["extract"]?.jsonPrimitive?.content ?: return emptyList()
        val resolvedTitle = page["title"]?.jsonPrimitive?.content ?: title
        val pageUrl = "https://en.wikiquote.org/wiki/${URLEncoder.encode(resolvedTitle.replace(' ', '_'), "UTF-8")}"

        val keywords = extractKeywords(topic)
        val lines = raw.split("\n")
            .map { it.trim() }
            .filter { line ->
                line.length in 55..380 &&
                    !line.startsWith("==") &&
                    !line.startsWith("See also") &&
                    !line.startsWith("External links") &&
                    !line.startsWith("Quotes about") &&
                    !line.contains("ISBN") &&
                    line.count { it == ' ' } >= 8
            }

        // Stop before "Quotes about" section if present
        val cutoffIndex = raw.indexOf("== Quotes about", ignoreCase = true)
        val ownQuotesRaw = if (cutoffIndex > 0) raw.substring(0, cutoffIndex) else raw
        val ownLines = ownQuotesRaw.split("\n")
            .map { it.trim() }
            .filter { it in lines }

        val ranked = ownLines.map { q ->
            val low = q.lowercase()
            val hits = keywords.count { kw -> low.contains(kw) }
            q to hits
        }.sortedByDescending { it.second }

        return ranked.take(2).map { (quote, _) ->
            SourceFact(
                id = "",
                speakerId = speaker.id,
                speakerName = speaker.displayName,
                sourceType = "Wikiquote",
                title = "$resolvedTitle — Wikiquote",
                url = pageUrl,
                excerpt = quote
            )
        }
    }

    private fun getJson(url: String): JsonObject? {
        return try {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", userAgent)
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    com.debatecast.app.util.AppLogger.w("SourceResearch", "HTTP ${resp.code} for ${url.take(90)}")
                    return null
                }
                val body = resp.body?.string() ?: return null
                json.parseToJsonElement(body).jsonObject
            }
        } catch (e: Exception) {
            com.debatecast.app.util.AppLogger.w("SourceResearch", "Fetch error for ${url.take(90)}: ${e.message}")
            null
        }
    }

    internal fun extractKeywords(topic: String): List<String> {
        val stopWords = setOf(
            "the", "and", "for", "with", "about", "that", "this", "from", "into", "over",
            "what", "should", "would", "could", "will", "have", "been", "being", "their",
            "they", "them", "than", "then", "does", "more", "most", "some", "such", "only",
            "very", "just", "like", "debate", "podcast", "future", "versus"
        )
        return topic.lowercase()
            .replace(Regex("[^a-z0-9\\s]"), " ")
            .split(Regex("\\s+"))
            .filter { it.length >= 3 && it !in stopWords }
            .distinct()
    }

    internal fun stripHtml(html: String): String =
        html.replace(Regex("<[^>]+>"), "")
            .replace("&quot;", "\"")
            .replace("&amp;", "&")
            .replace("&#039;", "'")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace(Regex("\\s+"), " ")
            .trim()
}
