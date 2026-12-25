package com.debatecast.app.data

import com.debatecast.app.model.WikidataCandidate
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

/**
 * Resolves a host name against the Wikidata Action API (wbsearchentities + wbgetentities)
 * to obtain canonical QID, description, occupation, and Wikipedia sitelink.
 * Supports disambiguation when multiple entities match a name.
 */
class WikidataIdentityResolver(
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()
) {
    private val userAgent = "DebateCastApp/2.0 (https://github.com/ariel6162/debatecast; personal-use)"

    suspend fun searchCandidates(
        nameQuery: String,
        limit: Int = 6
    ): Result<List<WikidataCandidate>> = withContext(Dispatchers.IO) {
        val clean = nameQuery.trim()
        if (clean.length < 2) {
            return@withContext Result.failure(IllegalArgumentException("Enter at least 2 characters for a host name"))
        }
        try {
            val encoded = URLEncoder.encode(clean, "UTF-8")
            val searchUrl =
                "https://www.wikidata.org/w/api.php?action=wbsearchentities&search=$encoded&language=en&limit=$limit&type=item&format=json"
            val searchBody = fetchString(searchUrl)
                ?: return@withContext Result.failure(IllegalStateException("Wikidata search request failed"))

            val baseCandidates = parseSearchEntitiesJson(searchBody)
            if (baseCandidates.isEmpty()) {
                return@withContext Result.success(emptyList())
            }

            // Enrich with P31 (instance of), P106 (occupation), and enwiki sitelink
            val qids = baseCandidates.map { it.qid }.take(limit)
            val detailsUrl =
                "https://www.wikidata.org/w/api.php?action=wbgetentities&ids=${qids.joinToString("|")}&props=claims|sitelinks|labels|descriptions&languages=en&sitefilter=enwiki&format=json"
            val detailsBody = fetchString(detailsUrl)
            if (detailsBody == null) {
                return@withContext Result.success(baseCandidates)
            }

            val parsedDetails = parseEntityDetailsJson(detailsBody)
            // Resolve occupation QIDs to English labels in a single batch call
            val occQids = parsedDetails.values.flatMap { it.occupationQids }.distinct().take(12)
            val occLabels = if (occQids.isNotEmpty()) {
                val occUrl =
                    "https://www.wikidata.org/w/api.php?action=wbgetentities&ids=${occQids.joinToString("|")}&props=labels&languages=en&format=json"
                fetchString(occUrl)?.let { parseEntityLabelsJson(it) } ?: emptyMap()
            } else {
                emptyMap()
            }

            val enriched = mergeSearchAndDetails(baseCandidates, parsedDetails, occLabels)
            Result.success(enriched)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun fetchString(url: String): String? {
        return try {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", userAgent)
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) null else resp.body?.string()
            }
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        internal data class EntityDetail(
            val qid: String,
            val isHuman: Boolean,
            val occupationQids: List<String>,
            val wikipediaTitle: String
        )

        /**
         * Pure parser for Wikidata `action=wbsearchentities` JSON responses.
         */
        fun parseSearchEntitiesJson(rawJson: String): List<WikidataCandidate> {
            val root = try {
                json.parseToJsonElement(rawJson).jsonObject
            } catch (_: Exception) {
                return emptyList()
            }
            val results = root["search"]?.jsonArray ?: return emptyList()
            val out = ArrayList<WikidataCandidate>(results.size)
            for (elem in results) {
                val obj = elem as? JsonObject ?: continue
                val qid = obj["id"]?.jsonPrimitive?.content?.trim().orEmpty()
                val label = obj["label"]?.jsonPrimitive?.content?.trim().orEmpty()
                if (qid.isEmpty() || label.isEmpty()) continue
                val description = obj["description"]?.jsonPrimitive?.content?.trim().orEmpty()
                val aliases = obj["aliases"]?.jsonArray
                    ?.mapNotNull { it.jsonPrimitive.content.trim().takeIf { a -> a.isNotEmpty() } }
                    ?: emptyList()
                out.add(
                    WikidataCandidate(
                        qid = qid,
                        label = label,
                        description = description,
                        occupation = inferOccupationFromDescription(description),
                        aliases = aliases,
                        wikipediaTitle = label
                    )
                )
            }
            return out
        }

        /**
         * Pure parser for Wikidata `action=wbgetentities` JSON with claims + enwiki sitelinks.
         */
        internal fun parseEntityDetailsJson(rawJson: String): Map<String, EntityDetail> {
            val root = try {
                json.parseToJsonElement(rawJson).jsonObject
            } catch (_: Exception) {
                return emptyMap()
            }
            val entities = root["entities"]?.jsonObject ?: return emptyMap()
            val out = LinkedHashMap<String, EntityDetail>()
            for ((qid, elem) in entities) {
                val obj = elem as? JsonObject ?: continue
                val claims = obj["claims"]?.jsonObject
                val p31Ids = extractClaimItemIds(claims, "P31")
                val p106Ids = extractClaimItemIds(claims, "P106")
                val isHuman = p31Ids.isEmpty() || "Q5" in p31Ids
                val enwikiTitle = obj["sitelinks"]?.jsonObject
                    ?.get("enwiki")?.jsonObject
                    ?.get("title")?.jsonPrimitive?.content?.trim()
                    .orEmpty()
                out[qid] = EntityDetail(
                    qid = qid,
                    isHuman = isHuman,
                    occupationQids = p106Ids.take(3),
                    wikipediaTitle = enwikiTitle
                )
            }
            return out
        }

        fun parseEntityLabelsJson(rawJson: String): Map<String, String> {
            val root = try {
                json.parseToJsonElement(rawJson).jsonObject
            } catch (_: Exception) {
                return emptyMap()
            }
            val entities = root["entities"]?.jsonObject ?: return emptyMap()
            val out = LinkedHashMap<String, String>()
            for ((qid, elem) in entities) {
                val label = (elem as? JsonObject)
                    ?.get("labels")?.jsonObject
                    ?.get("en")?.jsonObject
                    ?.get("value")?.jsonPrimitive?.content?.trim()
                if (!label.isNullOrEmpty()) {
                    out[qid] = label
                }
            }
            return out
        }

        internal fun mergeSearchAndDetails(
            base: List<WikidataCandidate>,
            details: Map<String, EntityDetail>,
            occupationLabels: Map<String, String>
        ): List<WikidataCandidate> {
            val merged = base.map { cand ->
                val detail = details[cand.qid]
                if (detail == null) {
                    cand
                } else {
                    val occFromClaims = detail.occupationQids
                        .mapNotNull { occupationLabels[it] }
                        .distinct()
                        .take(3)
                        .joinToString(", ")
                    cand.copy(
                        isHuman = detail.isHuman,
                        occupation = occFromClaims.ifBlank { cand.occupation },
                        wikipediaTitle = detail.wikipediaTitle.ifBlank { cand.wikipediaTitle }
                    )
                }
            }
            // Rank humans (Q5) first while preserving original Wikidata relevance order within each group
            return merged.sortedByDescending { it.isHuman }
        }

        private fun extractClaimItemIds(claims: JsonObject?, propertyId: String): List<String> {
            val arr = claims?.get(propertyId)?.jsonArray ?: return emptyList()
            val ids = mutableListOf<String>()
            for (stmt in arr) {
                val id = (stmt as? JsonObject)
                    ?.get("mainsnak")?.jsonObject
                    ?.get("datavalue")?.jsonObject
                    ?.get("value")?.jsonObject
                    ?.get("id")?.jsonPrimitive?.content
                if (!id.isNullOrBlank()) {
                    ids.add(id)
                }
            }
            return ids
        }

        internal fun inferOccupationFromDescription(description: String): String {
            if (description.isBlank()) return ""
            val trimmed = description.trim()
            val cut = trimmed.indexOf(" (")
            return (if (cut > 0) trimmed.substring(0, cut) else trimmed).take(80)
        }
    }
}
