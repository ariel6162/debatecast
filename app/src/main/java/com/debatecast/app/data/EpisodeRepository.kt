package com.debatecast.app.data

import android.content.Context
import com.debatecast.app.model.Episode
import com.debatecast.app.model.EpisodeStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.Locale

class EpisodeRepository(private val context: Context) {

    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
        encodeDefaults = true
    }

    private val episodesDir: File
        get() = File(context.filesDir, "episodes").apply { mkdirs() }

    private val _episodes = MutableStateFlow<List<Episode>>(emptyList())
    val episodes: StateFlow<List<Episode>> = _episodes.asStateFlow()

    init {
        recoverInterruptedEpisodes()
        refresh()
    }

    /**
     * Recovers any episode left in VOICING state if the app or process was killed mid-synthesis.
     */
    private fun recoverInterruptedEpisodes() {
        val files = episodesDir.listFiles { f -> f.extension == "json" } ?: return
        for (file in files) {
            try {
                val ep = json.decodeFromString<Episode>(file.readText())
                if (ep.status == EpisodeStatus.VOICING) {
                    val hasAudio = !ep.audioPath.isNullOrBlank() && File(ep.audioPath).length() > 1024L
                    val recovered = ep.copy(
                        status = if (hasAudio) EpisodeStatus.VOICED else EpisodeStatus.SCRIPT_READY
                    )
                    writeAtomic(file, json.encodeToString(recovered))
                }
            } catch (_: Exception) {
            }
        }
    }

    fun refresh() {
        val loaded = episodesDir.listFiles { f -> f.extension == "json" }
            ?.mapNotNull { file ->
                try {
                    json.decodeFromString<Episode>(file.readText())
                } catch (_: Exception) {
                    null
                }
            }
            ?.sortedByDescending { it.createdAtMs }
            ?: emptyList()
        _episodes.value = loaded
    }

    fun saveEpisode(episode: Episode) {
        val file = File(episodesDir, "${episode.id}.json")
        writeAtomic(file, json.encodeToString(episode))
        refresh()
    }

    private fun writeAtomic(target: File, content: String) {
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeText(content)
        if (!tmp.renameTo(target)) {
            target.writeText(content)
            tmp.delete()
        }
    }

    fun getEpisode(id: String): Episode? = _episodes.value.firstOrNull { it.id == id }

    fun getAudioOutputFile(episodeId: String): File = File(episodesDir, "${episodeId}.m4a")

    fun deleteEpisode(episodeId: String) {
        val ep = getEpisode(episodeId)
        ep?.audioPath?.let { File(it).delete() }
        File(episodesDir, "$episodeId.m4a").delete()
        File(episodesDir, "$episodeId.wav").delete()
        File(episodesDir, "$episodeId.json").delete()
        File(episodesDir, "$episodeId.json.tmp").delete()
        refresh()
    }

    fun totalStorageBytes(): Long {
        return episodesDir.listFiles()?.sumOf { it.length() } ?: 0L
    }

    companion object {
        fun formatTranscriptForShare(episode: Episode): String {
            val sb = StringBuilder()
            sb.appendLine(episode.title)
            sb.appendLine("Topic: ${episode.topic}")
            sb.appendLine("Speakers: ${episode.speakerNames.joinToString(", ")}")
            sb.appendLine()
            for (turn in episode.turns) {
                val ts = if (turn.startMs > 0L || episode.status == EpisodeStatus.VOICED) {
                    val sec = (turn.startMs / 1000L).coerceAtLeast(0L)
                    String.format(Locale.US, "[%d:%02d] ", sec / 60L, sec % 60L)
                } else {
                    ""
                }
                val cites = if (turn.sourceIds.isNotEmpty()) {
                    " [${turn.sourceIds.joinToString(", ")}]"
                } else {
                    ""
                }
                sb.appendLine("$ts${turn.speakerName}: ${turn.text}$cites")
                sb.appendLine()
            }
            if (episode.sources.isNotEmpty()) {
                sb.appendLine("--- Sources ---")
                for (src in episode.sources) {
                    sb.appendLine("[${src.id}] ${src.speakerName} (${src.sourceType} — ${src.title}): ${src.url}")
                }
            }
            return sb.toString().trim()
        }
    }
}
