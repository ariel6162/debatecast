package com.debatecast.app.engine

import android.content.Context
import com.debatecast.app.model.DialogueTurn
import com.debatecast.app.model.EpisodeLength
import com.debatecast.app.model.GroundingStatus
import com.debatecast.app.model.SourceFact
import com.debatecast.app.model.VoiceFigure
import com.debatecast.app.util.AppLogger
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.ai.edge.litertlm.ThinkingConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID

@Serializable
private data class RawScriptTurn(
    val speaker: String,
    val text: String,
    val sourceIds: List<String> = emptyList()
)

@Serializable
private data class RawScriptPayload(
    val title: String = "",
    val turns: List<RawScriptTurn> = emptyList(),
    val dialogue: List<RawScriptTurn> = emptyList(),
    val script: List<RawScriptTurn> = emptyList()
)

data class GeneratedScriptResult(
    val title: String,
    val turns: List<DialogueTurn>,
    val backendUsed: String
)

/**
 * On-device LLM debate script writer powered by Google LiteRT-LM (Gemma 4 E2B / E4B).
 * - Sets maxNumTokens = 4096 and disables hidden thinking tokens so Gemma 4 outputs clean JSON fast
 * - Strictly grounds every turn in retrieved real sources and verifies citations post-generation
 * - Closes the Engine immediately afterward so 100% of LLM RAM is freed before voice cloning
 */
class LiteRtScriptEngine(private val context: Context) {

    companion object {
        private const val TAG = "LiteRtScriptEngine"
        private const val MAX_NUM_TOKENS = 4096
    }

    suspend fun generateDebateScript(
        modelFile: File,
        speakers: List<VoiceFigure>,
        topic: String,
        sources: List<SourceFact>,
        length: EpisodeLength,
        includeHost: Boolean,
        onStreamProgress: (String, Float) -> Unit = { _, _ -> }
    ): GeneratedScriptResult = withContext(Dispatchers.Default) {
        AppLogger.i(
            TAG,
            "Starting script generation: model=${modelFile.name} (${modelFile.length()} bytes, exists=${modelFile.exists()}), " +
                "speakers=${speakers.map { it.displayName }}, topic='$topic', sources=${sources.size}, targetTurns=${length.targetTurns}"
        )
        require(modelFile.exists() && modelFile.length() > 100_000_000L) {
            "Local LLM model file missing or incomplete (${modelFile.length()} bytes)"
        }

        val systemPrompt = buildSystemPrompt(speakers, includeHost)
        val userPrompt = buildUserPrompt(speakers, topic, sources, length, includeHost)
        AppLogger.i(TAG, "Prompt sizes: system=${systemPrompt.length} chars, user=${userPrompt.length} chars")

        val (rawOutput, backendName) = InferenceSession(modelFile.absolutePath).use { session ->
            session.complete(systemPrompt, userPrompt) { partial ->
                val estFrac = (partial.length.toFloat() / (length.targetTurns * 220f)).coerceIn(0.05f, 0.95f)
                onStreamProgress(partial, estFrac)
            }
        }

        AppLogger.i(TAG, "Inference finished on $backendName: output=${rawOutput.length} chars")
        AppLogger.i(TAG, "Raw output head: ${rawOutput.take(500).replace('\n', ' ')}")
        if (rawOutput.length > 500) {
            AppLogger.i(TAG, "Raw output tail: ${rawOutput.takeLast(350).replace('\n', ' ')}")
        }

        val parsed = ScriptGroundingParser.parseAndVerify(
            rawModelOutput = rawOutput,
            topic = topic,
            speakers = speakers,
            sources = sources,
            includeHost = includeHost
        )
        AppLogger.i(TAG, "Parsed script '${parsed.first}' with ${parsed.second.size} turns")
        GeneratedScriptResult(
            title = parsed.first,
            turns = parsed.second,
            backendUsed = backendName
        )
    }

    // Reuse one model for profiling and drafting, with fresh conversations
    // for each prompt. Always unload it before returning to script review.
    suspend fun <T> withJsonSession(
        modelFile: File,
        block: suspend (suspend (String, String) -> String) -> T
    ): T = withContext(Dispatchers.Default) {
        InferenceSession(modelFile.absolutePath).use { session ->
            block { system, user ->
                val raw = session.complete(system, user) {}.first
                ScriptGroundingParser.extractJsonObject(ScriptGroundingParser.stripThinkingBlocks(raw))
            }
        }
    }

    private inner class InferenceSession(private val modelPath: String) : AutoCloseable {
        private val backends = listOf(
            "GPU" to Backend.GPU(),
            "CPU" to Backend.CPU(threadCount = 4)
        )
        private var backendIndex = 0
        private var loaded: Engine? = null

        override fun close() {
            val engine = loaded
            loaded = null
            engine?.close()
        }

        suspend fun complete(
            systemPrompt: String,
            userPrompt: String,
            onStreamChunk: (String) -> Unit
        ): Pair<String, String> {
            val errors = mutableListOf<String>()
            var lastError: Throwable? = null
            while (backendIndex < backends.size) {
                currentCoroutineContext().ensureActive()
                val (name, backend) = backends[backendIndex]
                val t0 = System.currentTimeMillis()
                try {
                    val engine = loaded ?: Engine(
                        EngineConfig(
                            modelPath = modelPath,
                            backend = backend,
                            maxNumTokens = MAX_NUM_TOKENS,
                            cacheDir = context.cacheDir.absolutePath
                        )
                    ).also {
                        loaded = it
                        it.initialize()
                        AppLogger.i(TAG, "Engine initialized on $name in ${System.currentTimeMillis() - t0} ms")
                    }

                    val convConfig = ConversationConfig(
                        systemInstruction = Contents.of(systemPrompt),
                        samplerConfig = SamplerConfig(
                            topK = 32,
                            topP = 0.9,
                            temperature = 0.35
                        ),
                        thinkingConfig = ThinkingConfig(enableThinking = false)
                    )
                    engine.createConversation(convConfig).use { conversation ->
                        val sb = StringBuilder()
                        var chunkCount = 0
                        var channelChars = 0
                        conversation.sendMessageAsync(userPrompt).collect { message ->
                            val textChunk = message.contents.contents
                                .filterIsInstance<Content.Text>()
                                .joinToString("") { it.text }
                                .ifEmpty { message.toString() }
                            if (message.channels.isNotEmpty()) {
                                channelChars += message.channels.values.sumOf { it.length }
                            }
                            if (textChunk.isNotEmpty()) {
                                sb.append(textChunk)
                                chunkCount++
                                onStreamChunk(sb.toString())
                            }
                        }
                        AppLogger.i(
                            TAG,
                            "$name stream completed in ${System.currentTimeMillis() - t0} ms " +
                                "(chunks=$chunkCount, textChars=${sb.length}, channelChars=$channelChars)"
                        )
                        val result = sb.toString().trim()
                        if (result.isNotEmpty()) {
                            return result to name
                        }
                        throw IllegalStateException("Model returned empty output on $name (channelChars=$channelChars)")
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (t: Throwable) {
                    val msg = "${t.javaClass.simpleName}: ${t.message ?: "(no message)"}"
                    errors.add("$name failed -> $msg")
                    AppLogger.e(TAG, "Backend $name failed after ${System.currentTimeMillis() - t0} ms: $msg", t)
                    lastError = t
                    close()
                    backendIndex++
                }
            }
            throw IllegalStateException("On-device LLM failed (${errors.joinToString(" | ")})", lastError)
        }
    }

    internal fun buildSystemPrompt(speakers: List<VoiceFigure>, includeHost: Boolean): String {
        val allowedSpeakers = buildList {
            if (includeHost) add("Host")
            addAll(speakers.map { it.displayName })
        }.joinToString(", ")

        return """
            You are an investigative documentary podcast scriptwriter.
            Write a natural English debate podcast script between: $allowedSpeakers.

            STRICT FACTUAL GROUNDING RULES:
            1. Write EXCLUSIVELY in English for spoken audio (no markdown, no stage directions, no brackets inside the spoken text).
            2. Every factual claim, quote, statistic, event, or stated position MUST come strictly from the provided [S#] source excerpts.
            3. NEVER invent quotes, dates, or positions not present in the sources.
            4. If a source does not directly cover the topic, connect the speaker's documented experience/philosophy from their [S#] source honestly.
            5. Every guest turn MUST cite 1+ valid source IDs in "sourceIds" (e.g. ["S1"]). Host turns may use [].
            6. Keep each turn concise and spoken-natural (2 to 3 sentences).

            OUTPUT ONLY VALID JSON (no intro, no markdown prose):
            {"title":"Short English title","turns":[{"speaker":"Exact name","text":"Spoken English line.","sourceIds":["S1"]}]}
        """.trimIndent()
    }

    internal fun buildUserPrompt(
        speakers: List<VoiceFigure>,
        topic: String,
        sources: List<SourceFact>,
        length: EpisodeLength,
        includeHost: Boolean
    ): String {
        // Keep sources concise so input stays comfortably within 4096 total token budget
        val cappedSources = sources.groupBy { it.speakerId }.values.flatMap { list ->
            list.take(3)
        }.take(12)

        val sb = StringBuilder()
        sb.appendLine("TOPIC: $topic")
        sb.appendLine("TARGET TURNS: ${length.targetTurns}")
        sb.appendLine("SPEAKERS: ${speakers.joinToString(", ") { it.displayName }}")
        if (includeHost) {
            sb.appendLine("Start with a 2-sentence Host intro, alternate speakers responding to each other's grounded points, and close with a 1-sentence Host sign-off.")
        } else {
            sb.appendLine("Start directly with the first guest and alternate speakers responding to each other's grounded points.")
        }
        sb.appendLine()
        sb.appendLine("VERIFIED REAL SOURCES:")
        for (src in cappedSources) {
            sb.appendLine("[${src.id}] (${src.speakerName} - ${src.sourceType}: ${src.title}): ${src.excerpt.take(320)}")
        }
        sb.appendLine()
        sb.appendLine("Return ONLY valid JSON matching {\"title\":\"...\",\"turns\":[{\"speaker\":\"...\",\"text\":\"...\",\"sourceIds\":[\"S1\"]}]}.")
        return sb.toString()
    }
}

/**
 * Pure Kotlin parser & grounding verifier (unit-testable without Android runtime).
 * Handles clean JSON, thinking-tag output, truncated JSON turn recovery, and plain Speaker: line fallback.
 */
object ScriptGroundingParser {

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    fun parseAndVerify(
        rawModelOutput: String,
        topic: String,
        speakers: List<VoiceFigure>,
        sources: List<SourceFact>,
        includeHost: Boolean
    ): Pair<String, List<DialogueTurn>> {
        val stripped = stripThinkingBlocks(rawModelOutput)
        val payload = parsePayloadResilient(stripped, topic, speakers)

        val rawTurns = when {
            payload.turns.isNotEmpty() -> payload.turns
            payload.dialogue.isNotEmpty() -> payload.dialogue
            payload.script.isNotEmpty() -> payload.script
            else -> emptyList()
        }

        val sourceById = sources.associateBy { it.id.uppercase() }
        val turns = rawTurns.mapNotNull { raw ->
            val cleanText = sanitizeSpokenText(raw.text)
            if (cleanText.length < 8) return@mapNotNull null

            val resolvedSpeaker = resolveSpeaker(raw.speaker, speakers, includeHost)
            val isHost = resolvedSpeaker.first == "host"
            val validIds = raw.sourceIds
                .map { it.trim().uppercase().removePrefix("[").removeSuffix("]") }
                .filter { it in sourceById }
                .distinct()

            if (isHost) {
                DialogueTurn(
                    id = UUID.randomUUID().toString(),
                    speakerId = "host",
                    speakerName = "Host",
                    text = cleanText,
                    sourceIds = validIds,
                    groundingStatus = GroundingStatus.HOST_TRANSITION,
                    groundingScore = 1f,
                    groundingNote = "Neutral host transition"
                )
            } else {
                val effectiveIds = if (validIds.isNotEmpty()) {
                    validIds
                } else {
                    findBestMatchingSources(cleanText, resolvedSpeaker.first, sources)
                }

                val overlap = computeLexicalGrounding(
                    spokenText = cleanText,
                    citedSources = effectiveIds.mapNotNull { sourceById[it] }
                )

                val status = when {
                    effectiveIds.isEmpty() -> GroundingStatus.UNVERIFIED
                    overlap >= 0.14f -> GroundingStatus.VERIFIED
                    else -> GroundingStatus.PARTIAL
                }

                val note = when (status) {
                    GroundingStatus.VERIFIED -> "Grounded in ${effectiveIds.joinToString(", ")}"
                    GroundingStatus.PARTIAL -> "Paraphrased from ${effectiveIds.joinToString(", ")} — review before voicing"
                    GroundingStatus.UNVERIFIED -> "No matching source cited — edit or remove"
                    GroundingStatus.HOST_TRANSITION -> "Host"
                }

                DialogueTurn(
                    id = UUID.randomUUID().toString(),
                    speakerId = resolvedSpeaker.first,
                    speakerName = resolvedSpeaker.second,
                    text = cleanText,
                    sourceIds = effectiveIds,
                    groundingStatus = status,
                    groundingScore = overlap,
                    groundingNote = note
                )
            }
        }

        val finalTitle = payload.title.trim().ifBlank {
            "${speakers.joinToString(" vs. ") { it.displayName }}: $topic"
        }

        if (turns.isEmpty()) {
            val preview = stripped.take(260).replace('\n', ' ')
            throw IllegalStateException("Script parser found 0 valid dialogue turns. Model preview: \"$preview\"")
        }
        return finalTitle to turns
    }

    internal fun stripThinkingBlocks(raw: String): String {
        return raw
            .replace(Regex("<\\|thought\\|>[\\s\\S]*?<\\|thought\\|>"), "")
            .replace(Regex("<think>[\\s\\S]*?</think>", RegexOption.IGNORE_CASE), "")
            .replace(Regex("<\\|channel\\|>thought[\\s\\S]*?<\\|message\\|>"), "")
            .trim()
    }

    private fun parsePayloadResilient(
        text: String,
        topic: String,
        speakers: List<VoiceFigure>
    ): RawScriptPayload {
        // 1. Standard JSON object parse
        val extractedObj = extractJsonObject(text)
        try {
            val p = json.decodeFromString<RawScriptPayload>(extractedObj)
            if (p.turns.isNotEmpty() || p.dialogue.isNotEmpty() || p.script.isNotEmpty()) {
                return p
            }
        } catch (_: Exception) {
        }

        // 2. Raw JSON array of turns parse
        val firstBracket = text.indexOf('[')
        val lastBracket = text.lastIndexOf(']')
        if (firstBracket >= 0 && lastBracket > firstBracket) {
            try {
                val list = json.decodeFromString<List<RawScriptTurn>>(text.substring(firstBracket, lastBracket + 1))
                if (list.isNotEmpty()) {
                    return RawScriptPayload(title = extractTitleRegex(text), turns = list)
                }
            } catch (_: Exception) {
            }
        }

        // 3. Truncated-JSON object-by-object recovery
        val recoveredTurns = recoverIndividualJsonTurns(text)
        if (recoveredTurns.isNotEmpty()) {
            return RawScriptPayload(title = extractTitleRegex(text), turns = recoveredTurns)
        }

        // 4. Plain text Speaker: line fallback
        return fallbackLineParser(text, topic, speakers)
    }

    private fun extractTitleRegex(text: String): String {
        val m = Regex("\"title\"\\s*:\\s*\"([^\"]{3,120})\"").find(text)
        return m?.groupValues?.get(1)?.trim() ?: ""
    }

    private fun recoverIndividualJsonTurns(text: String): List<RawScriptTurn> {
        val objRegex = Regex("\\{[^{}]*\"speaker\"\\s*:\\s*\"[^\"]+\"[^{}]*\"text\"\\s*:\\s*\"(?:\\\\.|[^\"\\\\])+\"[^{}]*\\}")
        val recovered = mutableListOf<RawScriptTurn>()
        for (match in objRegex.findAll(text)) {
            val candidate = match.value
            try {
                recovered.add(json.decodeFromString<RawScriptTurn>(candidate))
            } catch (_: Exception) {
                val spk = Regex("\"speaker\"\\s*:\\s*\"([^\"]+)\"").find(candidate)?.groupValues?.get(1)
                val body = Regex("\"text\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])+)\"").find(candidate)?.groupValues?.get(1)
                val ids = Regex("S\\d+").findAll(
                    Regex("\"sourceIds\"\\s*:\\s*\\[([^\\]]*)\\]").find(candidate)?.groupValues?.get(1) ?: ""
                ).map { it.value }.toList()
                if (!spk.isNullOrBlank() && !body.isNullOrBlank()) {
                    recovered.add(RawScriptTurn(spk, body.replace("\\\"", "\"").replace("\\n", " "), ids))
                }
            }
        }
        return recovered
    }

    internal fun extractJsonObject(raw: String): String {
        val fenced = Regex("```(?:json)?\\s*(\\{[\\s\\S]*?\\})\\s*```").find(raw)?.groupValues?.get(1)
        if (fenced != null) return fenced.trim()
        val firstBrace = raw.indexOf('{')
        val lastBrace = raw.lastIndexOf('}')
        if (firstBrace >= 0 && lastBrace > firstBrace) {
            return raw.substring(firstBrace, lastBrace + 1)
        }
        return raw.trim()
    }

    private fun fallbackLineParser(
        raw: String,
        topic: String,
        speakers: List<VoiceFigure>
    ): RawScriptPayload {
        val turns = mutableListOf<RawScriptTurn>()
        val lineRegex = Regex("^\\*{0,2}([A-Za-z .'-]{2,35})\\*{0,2}:\\s*(.+)$")
        for (line in raw.lines()) {
            val m = lineRegex.find(line.trim()) ?: continue
            val spk = m.groupValues[1].trim()
            val body = m.groupValues[2].trim()
            if (spk.lowercase() in setOf("title", "topic", "speakers", "note", "source")) continue
            val cited = Regex("\\[(S\\d+)\\]").findAll(body).map { it.groupValues[1] }.toList()
            turns.add(RawScriptTurn(spk, body, cited))
        }
        return RawScriptPayload(
            title = "${speakers.joinToString(" & ") { it.displayName }} on $topic",
            turns = turns
        )
    }

    internal fun sanitizeSpokenText(text: String): String {
        return text
            .replace(Regex("\\[S\\d+(?:,\\s*S\\d+)*\\]"), "")
            .replace(Regex("\\*[^*]+\\*"), "")
            .replace(Regex("\\([^)]*\\)"), "")
            .replace("\"", "")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun resolveSpeaker(
        rawName: String,
        speakers: List<VoiceFigure>,
        includeHost: Boolean
    ): Pair<String, String> {
        val low = rawName.trim().lowercase()
        if (includeHost && (low == "host" || low == "moderator" || low == "narrator")) {
            return "host" to "Host"
        }
        val exact = speakers.firstOrNull { it.displayName.lowercase() == low }
        if (exact != null) return exact.id to exact.displayName
        val partial = speakers.firstOrNull { fig ->
            val parts = fig.displayName.lowercase().split(" ")
            parts.any { p -> p.length >= 3 && low.contains(p) } || fig.displayName.lowercase().contains(low)
        }
        if (partial != null) return partial.id to partial.displayName
        val fallback = speakers.first()
        return fallback.id to fallback.displayName
    }

    private fun findBestMatchingSources(
        spokenText: String,
        speakerId: String,
        sources: List<SourceFact>
    ): List<String> {
        val candidateSources = sources.filter { it.speakerId == speakerId || it.speakerId == "topic" }
        val scored = candidateSources.map { src ->
            src.id to computeLexicalGrounding(spokenText, listOf(src))
        }.sortedByDescending { it.second }
        return scored.firstOrNull { it.second >= 0.12f }?.let { listOf(it.first) } ?: emptyList()
    }

    internal fun computeLexicalGrounding(spokenText: String, citedSources: List<SourceFact>): Float {
        if (citedSources.isEmpty()) return 0f
        val stopWords = setOf(
            "the", "and", "that", "this", "with", "from", "have", "what", "when", "where",
            "which", "their", "there", "about", "would", "could", "should", "they", "them",
            "into", "your", "just", "like", "know", "think", "really", "very", "more", "most",
            "been", "being", "were", "will", "here", "than", "then", "also", "some", "make"
        )
        val spokenTokens = tokenize(spokenText).filter { it !in stopWords }.toSet()
        if (spokenTokens.isEmpty()) return 0f
        val sourceTokens = citedSources
            .flatMap { tokenize(it.excerpt) + tokenize(it.title) }
            .filter { it !in stopWords }
            .toSet()
        val hits = spokenTokens.count { tok ->
            tok in sourceTokens || (tok.length >= 5 && sourceTokens.any { s -> s.startsWith(tok.take(5)) })
        }
        return hits.toFloat() / spokenTokens.size.coerceAtLeast(1)
    }

    private fun tokenize(text: String): List<String> =
        text.lowercase()
            .replace(Regex("[^a-z0-9\\s]"), " ")
            .split(Regex("\\s+"))
            .filter { it.length >= 4 }
}
