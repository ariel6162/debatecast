package com.debatecast.app.data

import com.debatecast.app.model.VoiceFigure
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * Automatically finds a clean English voice recording on the web for any public figure
 * not yet in the curated verified catalog:
 *   1. Wikimedia Commons (public speeches & press conferences — filters out Spoken Wikipedia narrators)
 *   2. Internet Archive (public audio speeches & lectures)
 *   3. Apple Podcasts Search API (public studio interviews — uses mid-episode byte slice)
 */
class OnlineVoiceFinder(
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val userAgent = "DebateCastApp/1.0 (https://github.com/ariel6162/debatecast; personal-use)"

    private val palette = listOf(
        0xFFF59E0BL,
        0xFF22D3EEL,
        0xFFA78BFAL,
        0xFF34D399L,
        0xFFFB7185L,
        0xFF60A5FAL
    )

    suspend fun findVoiceForName(
        personName: String,
        onStatus: (String) -> Unit = {}
    ): Result<VoiceFigure> = withContext(Dispatchers.IO) {
        val cleanName = personName.trim()
        if (cleanName.length < 2) {
            return@withContext Result.failure(IllegalArgumentException("Please enter a valid name"))
        }

        val id = cleanName.lowercase()
            .replace(Regex("[^a-z0-9]+"), "_")
            .trim('_')
        val color = palette[Math.abs(id.hashCode()) % palette.size]

        // 1. Try Wikimedia Commons speeches first (highest solo-speaker accuracy)
        onStatus("Searching Wikimedia Commons for $cleanName...")
        searchWikimediaSpeech(cleanName)?.let { (url, note) ->
            return@withContext Result.success(
                VoiceFigure(
                    id = id,
                    displayName = cleanName,
                    category = "Auto-Found",
                    bioHint = note,
                    verified = false,
                    audioUrl = url,
                    trimStartSec = 10f,
                    trimEndSec = 32f,
                    wikipediaTitle = cleanName,
                    wikiquoteTitle = cleanName,
                    accentColorHex = color,
                    isCustom = true
                )
            )
        }

        // 2. Try Internet Archive speeches/lectures
        onStatus("Searching Internet Archive for $cleanName...")
        searchInternetArchiveSpeech(cleanName)?.let { (url, note) ->
            return@withContext Result.success(
                VoiceFigure(
                    id = id,
                    displayName = cleanName,
                    category = "Auto-Found",
                    bioHint = note,
                    verified = false,
                    audioUrl = url,
                    byteStart = 200_000L,
                    byteEnd = 750_000L,
                    wikipediaTitle = cleanName,
                    wikiquoteTitle = cleanName,
                    accentColorHex = color,
                    isCustom = true
                )
            )
        }

        // 3. Try Apple Podcasts Search API for studio interviews (with HTTP Range mid-episode)
        onStatus("Searching public podcast interviews for $cleanName...")
        searchPodcastInterview(cleanName)?.let { (url, contentLength, note) ->
            val midStart = if (contentLength > 10_000_000L) (contentLength * 0.25).toLong() else 250_000L
            val midEnd = if (contentLength > 10_000_000L) midStart + 520_000L else 0L
            return@withContext Result.success(
                VoiceFigure(
                    id = id,
                    displayName = cleanName,
                    category = "Auto-Found",
                    bioHint = note,
                    verified = false,
                    audioUrl = url,
                    byteStart = midStart,
                    byteEnd = midEnd,
                    trimStartSec = 0f,
                    trimEndSec = 24f,
                    wikipediaTitle = cleanName,
                    wikiquoteTitle = cleanName,
                    accentColorHex = color,
                    isCustom = true
                )
            )
        }

        Result.failure(
            IllegalStateException("Could not find a clean public English recording for \"$cleanName\".")
        )
    }

    internal fun searchWikimediaSpeechCandidates(name: String, limit: Int = 3): List<Pair<String, String>> {
        val encoded = URLEncoder.encode("$name speech OR address OR interview filetype:audio", "UTF-8")
        val searchUrl =
            "https://commons.wikimedia.org/w/api.php?action=query&list=search&srsearch=$encoded&srnamespace=6&srlimit=8&format=json"
        val root = getJson(searchUrl) ?: return emptyList()
        val hits = root["query"]?.jsonObject?.get("search")?.jsonArray ?: return emptyList()
        val lastName = name.split(" ").last().lowercase()

        val goodTitles = hits.mapNotNull { it.jsonObject["title"]?.jsonPrimitive?.content }
            .filter { t ->
                val low = t.lowercase()
                low.contains(lastName) &&
                    !low.contains("en-") &&
                    !low.contains("de-") &&
                    !low.contains("fr-") &&
                    !low.contains("-article") &&
                    !low.contains("pronunciation") &&
                    !low.contains("librivox") &&
                    (low.endsWith(".mp3") || low.endsWith(".ogg") || low.endsWith(".oga") || low.endsWith(".wav"))
            }
            .take(5)

        if (goodTitles.isEmpty()) return emptyList()
        val titlesParam = URLEncoder.encode(goodTitles.joinToString("|"), "UTF-8")
        val infoUrl =
            "https://commons.wikimedia.org/w/api.php?action=query&titles=$titlesParam&prop=imageinfo&iiprop=url|duration|mime&format=json"
        val infoRoot = getJson(infoUrl) ?: return emptyList()
        val pages = infoRoot["query"]?.jsonObject?.get("pages")?.jsonObject ?: return emptyList()
        val out = mutableListOf<Pair<String, String>>()
        for (page in pages.values) {
            if (out.size >= limit) break
            val obj = page.jsonObject
            val title = obj["title"]?.jsonPrimitive?.content ?: continue
            val ii = obj["imageinfo"]?.jsonArray?.firstOrNull()?.jsonObject ?: continue
            val dur = ii["duration"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: 0.0
            val url = ii["url"]?.jsonPrimitive?.content ?: continue
            if (dur >= 15.0) {
                out.add(url to "Wikimedia Commons: ${title.removePrefix("File:").take(50)}")
            }
        }
        return out
    }

    private fun searchWikimediaSpeech(name: String): Pair<String, String>? =
        searchWikimediaSpeechCandidates(name, limit = 1).firstOrNull()

    internal fun searchInternetArchiveCandidates(name: String, limit: Int = 3): List<Pair<String, String>> {
        val q = URLEncoder.encode("title:(\"$name\") AND mediatype:audio", "UTF-8")
        val url =
            "https://archive.org/advancedsearch.php?q=$q&fl[]=identifier&fl[]=title&sort[]=downloads+desc&rows=6&output=json"
        val root = getJson(url) ?: return emptyList()
        val docs = root["response"]?.jsonObject?.get("docs")?.jsonArray ?: return emptyList()
        val out = mutableListOf<Pair<String, String>>()
        for (doc in docs) {
            if (out.size >= limit) break
            val ident = doc.jsonObject["identifier"]?.jsonPrimitive?.content ?: continue
            val title = doc.jsonObject["title"]?.jsonPrimitive?.content ?: ident
            if (ident.lowercase().contains("librivox") || title.lowercase().contains("audiobook")) continue
            val meta = getJson("https://archive.org/metadata/$ident") ?: continue
            val files = meta["files"]?.jsonArray ?: continue
            for (f in files) {
                val fname = f.jsonObject["name"]?.jsonPrimitive?.content ?: continue
                if (fname.lowercase().endsWith(".mp3") && !fname.lowercase().contains("64kb")) {
                    val fileUrl = "https://archive.org/download/$ident/${URLEncoder.encode(fname, "UTF-8").replace("+", "%20")}"
                    out.add(fileUrl to "Internet Archive: ${title.take(50)}")
                    break
                }
            }
        }
        return out
    }

    private fun searchInternetArchiveSpeech(name: String): Pair<String, String>? =
        searchInternetArchiveCandidates(name, limit = 1).firstOrNull()

    private fun searchPodcastInterview(name: String): Triple<String, Long, String>? {
        val term = URLEncoder.encode("$name interview", "UTF-8")
        val url = "https://itunes.apple.com/search?media=podcast&entity=podcastEpisode&term=$term&limit=8"
        val root = getJson(url) ?: return null
        val results = root["results"]?.jsonArray ?: return null
        val lowName = name.lowercase()
        for (item in results) {
            val obj = item.jsonObject
            val epUrl = obj["episodeUrl"]?.jsonPrimitive?.content ?: continue
            val trackName = obj["trackName"]?.jsonPrimitive?.content ?: ""
            val colName = obj["collectionName"]?.jsonPrimitive?.content ?: ""
            if (!trackName.lowercase().contains(lowName) && !colName.lowercase().contains(lowName)) continue
            if (!epUrl.startsWith("https://")) continue
            // Quick HEAD verify so we never pick dead redirects
            val headLen = checkAudioHead(epUrl) ?: continue
            return Triple(epUrl, headLen, "Podcast: ${colName.take(40)}")
        }
        return null
    }

    private fun checkAudioHead(url: String): Long? {
        return try {
            val req = Request.Builder()
                .url(url)
                .head()
                .header("User-Agent", userAgent)
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val ctype = resp.header("Content-Type") ?: ""
                if (ctype.startsWith("text/")) return null
                val len = resp.header("Content-Length")?.toLongOrNull() ?: 0L
                if (len in 1L..50_000L) return null
                len
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun getJson(url: String) = try {
        val req = Request.Builder().url(url).header("User-Agent", userAgent).build()
        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) null
            else resp.body?.string()?.let { json.parseToJsonElement(it).jsonObject }
        }
    } catch (_: Exception) {
        null
    }
}
