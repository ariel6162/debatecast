package com.debatecast.app.data

import android.content.Context
import com.debatecast.app.model.Episode
import com.debatecast.app.model.EpisodeChaptersCodec
import com.debatecast.app.model.EpisodeChaptersSidecar
import com.debatecast.app.model.EpisodeStatus
import com.debatecast.app.model.GroundingStatus
import com.debatecast.app.model.TurnType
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

    private fun isEpisodeMetadataFile(file: File): Boolean =
        file.isFile && file.extension == "json" && !file.name.endsWith(".chapters.json")

    /**
     * Recovers any episode left in VOICING state if the app or process was killed mid-synthesis.
     */
    private fun recoverInterruptedEpisodes() {
        val files = episodesDir.listFiles { f -> isEpisodeMetadataFile(f) } ?: return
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
        val loaded = episodesDir.listFiles { f -> isEpisodeMetadataFile(f) }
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

    fun getChaptersOutputFile(episodeId: String): File = File(episodesDir, "${episodeId}.chapters.json")

    fun getTurnCacheDir(episodeId: String): File = File(episodesDir, "turn_cache/$episodeId")

    fun loadChapters(episode: Episode): EpisodeChaptersSidecar? {
        val file = episode.chaptersPath?.let(::File)?.takeIf { it.isFile }
            ?: getChaptersOutputFile(episode.id).takeIf { it.isFile }
            ?: return null
        return EpisodeChaptersCodec.readSidecar(file)
    }

    fun deleteEpisode(episodeId: String) {
        val ep = getEpisode(episodeId)
        ep?.audioPath?.let { File(it).delete() }
        ep?.chaptersPath?.let { File(it).delete() }
        File(episodesDir, "$episodeId.m4a").delete()
        File(episodesDir, "$episodeId.wav").delete()
        File(episodesDir, "$episodeId.chapters.json").delete()
        File(episodesDir, "$episodeId.chapters.json.tmp").delete()
        File(episodesDir, "$episodeId.json").delete()
        File(episodesDir, "$episodeId.json.tmp").delete()
        getTurnCacheDir(episodeId).deleteRecursively()
        refresh()
    }

    fun totalStorageBytes(): Long {
        return episodesDir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    companion object {
        fun formatTranscriptForShare(episode: Episode): String {
            val sb = StringBuilder()
            sb.appendLine(episode.effectiveSyntheticLabel)
            sb.appendLine(episode.title)
            sb.appendLine("Topic: ${episode.topic}")
            sb.appendLine("Speakers: ${episode.speakerNames.joinToString(", ")}")
            sb.appendLine()
            for (turn in episode.turns) {
                val ts = if (turn.isSpoken && (turn.startMs > 0L || episode.status == EpisodeStatus.VOICED)) {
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
                val kind = when {
                    episode.hostScript == null -> ""
                    turn.type == TurnType.VERBATIM_QUOTE &&
                        turn.groundingStatus != GroundingStatus.VERIFIED -> " [Unverified quote]"
                    else -> " [${turn.type.label}]"
                }
                sb.appendLine("$ts${turn.speakerName}$kind: ${turn.text}$cites")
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
