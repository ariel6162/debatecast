package com.debatecast.app.data

import com.debatecast.app.engine.HostScriptWriter
import com.debatecast.app.engine.LiteRtScriptEngine
import com.debatecast.app.engine.StyleProfiler
import com.debatecast.app.model.Episode
import com.debatecast.app.model.VoiceFigure
import java.io.File
import java.util.UUID

class HostEpisodePipeline(
    private val repository: HostRepository,
    private val researchService: SourceResearchService,
    private val engine: LiteRtScriptEngine
) {
    suspend fun draft(
        model: File,
        ids: List<String>,
        topic: String,
        previous: Episode?,
        turnId: String?,
        progress: (String, Float) -> Unit
    ): Episode {
        require(ids.size == 2 && ids.distinct().size == 2) { "Choose two different hosts." }
        require(topic.isNotBlank()) { "Enter an episode topic." }
        val selected = ids.map { id ->
            requireNotNull(repository.getHost(id)?.takeIf { it.isVerified && it.referenceClips.isNotEmpty() }) {
                "Host unavailable. Check the Hosts tab and re-verify the voice."
            }
        }
        val base = if (turnId != null) {
            // Preserve the reviewed source IDs and excerpts during single-turn replacement.
            requireNotNull(previous)
        } else {
            val figures = selected.map { host ->
                VoiceFigure(
                    id = host.id, displayName = host.displayName, category = "Host Library",
                    audioUrl = host.referenceClips.first().wavPath,
                    wikipediaTitle = host.wikipediaTitle, wikiquoteTitle = host.wikiquoteTitle
                )
            }
            val research = researchService.researchDebate(figures, topic) { progress(it, 0.15f) }
            require(research.sources.isNotEmpty()) { "No sources retrieved. Check your internet connection." }
            Episode(
                id = previous?.id ?: "ep_${UUID.randomUUID()}",
                title = topic, topic = topic, createdAtMs = previous?.createdAtMs ?: System.currentTimeMillis(),
                speakerIds = ids, speakerNames = selected.map { it.displayName }, includeHost = false,
                sources = research.sources, researchWarnings = research.warnings
            )
        }
        return engine.withJsonSession(model) { complete ->
            val profiled = selected.mapIndexed { index, host ->
                progress("Preparing ${host.displayName}’s style…", 0.25f + index * 0.12f)
                val result = StyleProfiler.profile(host, base.sources, complete)
                if (result !== host) repository.cacheStyle(host, result)
                result
            }
            val writer = HostScriptWriter(profiled, complete)
            if (turnId != null) {
                progress("Rewriting one turn…", 0.6f)
                writer.regenerate(base, turnId)
            } else {
                writer.draft(base) { part -> progress("Writing part $part of 3…", 0.35f + part * 0.16f) }
            }
        }
    }
}
