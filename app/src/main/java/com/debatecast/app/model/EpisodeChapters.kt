package com.debatecast.app.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

/**
 * Podcasting 2.0-compatible chapter entry stored in `<episodeId>.chapters.json`.
 */
@Serializable
data class EpisodeChapter(
    val startTimeSec: Double,
    val startMs: Long,
    val endMs: Long,
    val title: String,
    val speakerName: String = "",
    val kind: String = "SECTION"
)

/**
 * Sidecar chapters manifest exported alongside every mastered episode M4A/WAV.
 */
@Serializable
data class EpisodeChaptersSidecar(
    val version: String = "1.2.0",
    val episodeId: String,
    val title: String,
    val syntheticLabel: String = HostScript.LABEL,
    val durationMs: Long,
    val loudnessLufs: Double? = null,
    val chapters: List<EpisodeChapter> = emptyList()
)

object EpisodeChaptersCodec {
    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
        encodeDefaults = true
    }

    fun encodeJson(sidecar: EpisodeChaptersSidecar): String =
        json.encodeToString(sidecar)

    fun decodeJson(raw: String): EpisodeChaptersSidecar? = try {
        json.decodeFromString<EpisodeChaptersSidecar>(raw)
    } catch (_: Exception) {
        null
    }

    fun writeSidecar(file: File, sidecar: EpisodeChaptersSidecar) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeText(encodeJson(sidecar))
        if (!tmp.renameTo(file)) {
            file.writeText(encodeJson(sidecar))
            tmp.delete()
        }
    }

    fun readSidecar(file: File): EpisodeChaptersSidecar? {
        if (!file.isFile) return null
        return try {
            decodeJson(file.readText())
        } catch (_: Exception) {
            null
        }
    }
}
