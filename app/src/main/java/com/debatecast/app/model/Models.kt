package com.debatecast.app.model

import kotlinx.serialization.Serializable

@Serializable
data class VoiceFigure(
    val id: String,
    val displayName: String,
    val category: String,
    val bioHint: String = "",
    val verified: Boolean = true,
    val audioUrl: String,
    val byteStart: Long = 0L,
    val byteEnd: Long = 0L,
    val trimStartSec: Float = 0f,
    val trimEndSec: Float = 14f,
    val sampleTranscript: String = "",
    val wikipediaTitle: String = "",
    val wikiquoteTitle: String = "",
    val accentColorHex: Long = 0xFFF59E0BL,
    val isCustom: Boolean = false
)

@Serializable
data class VoiceCatalog(
    val version: Int = 1,
    val updatedAt: String = "",
    val figures: List<VoiceFigure> = emptyList()
)

@Serializable
data class SourceFact(
    val id: String,
    val speakerId: String,
    val speakerName: String,
    val sourceType: String, // "Wikipedia", "Wikiquote", "Public Speech", "Web Reference"
    val title: String,
    val url: String,
    val excerpt: String
)

@Serializable
enum class GroundingStatus {
    VERIFIED,
    PARTIAL,
    UNVERIFIED,
    HOST_TRANSITION
}

@Serializable
data class DialogueTurn(
    val id: String,
    val speakerId: String,
    val speakerName: String,
    val text: String,
    val sourceIds: List<String> = emptyList(),
    val groundingStatus: GroundingStatus = GroundingStatus.VERIFIED,
    val groundingScore: Float = 1.0f,
    val groundingNote: String = "",
    val startMs: Long = 0L,
    val endMs: Long = 0L,
    val type: TurnType = TurnType.DIALOGUE
) {
    val isSpoken: Boolean get() = type != TurnType.DIRECTION
}

@Serializable
enum class EpisodeStatus {
    SCRIPT_READY,
    VOICING,
    VOICED,
    FAILED
}

@Serializable
enum class EpisodeLength(val label: String, val targetTurns: Int, val approxMinutes: String) {
    SHORT("Quick", 8, "~2 min"),
    MEDIUM("Standard", 14, "~4 min"),
    DEEP("Deep Dive", 22, "~7 min")
}

@Serializable
data class Episode(
    val id: String,
    val title: String,
    val topic: String,
    val createdAtMs: Long,
    val speakerIds: List<String>,
    val speakerNames: List<String>,
    val includeHost: Boolean = true,
    val sources: List<SourceFact> = emptyList(),
    val turns: List<DialogueTurn> = emptyList(),
    val audioPath: String? = null,
    val durationMs: Long = 0L,
    val status: EpisodeStatus = EpisodeStatus.SCRIPT_READY,
    val researchWarnings: List<String> = emptyList(),
    // Absent in existing catalogue debates. Keep the review rules with the draft,
    // even if a host is later removed or re-verified.
    val hostScript: HostScript? = null,
    // Stage 3 mastering & library metadata (optional for backward compatibility with older JSON)
    val chaptersPath: String? = null,
    val loudnessLufs: Double? = null,
    val syntheticLabel: String? = null
) {
    val spokenTurns: List<DialogueTurn> get() = turns.filter { it.isSpoken }
    val effectiveSyntheticLabel: String
        get() = syntheticLabel?.takeIf { it.isNotBlank() }
            ?: hostScript?.syntheticLabel?.takeIf { it.isNotBlank() }
            ?: HostScript.LABEL
}

enum class LlmModelTier(
    val id: String,
    val displayName: String,
    val fileName: String,
    val downloadUrl: String,
    val expectedSizeBytes: Long,
    val sizeLabel: String
) {
    GEMMA_4_E2B(
        id = "gemma_4_e2b",
        displayName = "Gemma 4 E2B (Fast & Balanced)",
        fileName = "gemma-4-E2B-it.litertlm",
        downloadUrl = "https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/main/gemma-4-E2B-it.litertlm",
        expectedSizeBytes = 2_481_831_936L,
        sizeLabel = "2.31 GB"
    ),
    GEMMA_4_E4B(
        id = "gemma_4_e4b",
        displayName = "Gemma 4 E4B (Higher Depth)",
        fileName = "gemma-4-E4B-it.litertlm",
        downloadUrl = "https://huggingface.co/litert-community/gemma-4-E4B-it-litert-lm/resolve/main/gemma-4-E4B-it.litertlm",
        expectedSizeBytes = 3_486_040_064L,
        sizeLabel = "3.25 GB"
    )
}

data class ModelRuntimeStatus(
    val llmTier: LlmModelTier = LlmModelTier.GEMMA_4_E2B,
    val llmReady: Boolean = false,
    val llmBytesDownloaded: Long = 0L,
    val ttsReady: Boolean = false,
    val speakerEmbeddingReady: Boolean = false,
    val isDownloading: Boolean = false,
    val activeDownloadLabel: String = "",
    val activeDownloadProgress: Float = 0f,
    val errorMessage: String? = null
) {
    val allModelsReady: Boolean get() = llmReady && ttsReady
}

data class UpdateInfo(
    val currentVersion: String,
    val currentVersionCode: Int = 0,
    val latestVersion: String,
    val latestVersionCode: Int? = null,
    val hasAppUpdate: Boolean,
    val apkDownloadUrl: String? = null,
    val releaseNotes: String = "",
    val manifestUrl: String = "",
    val catalogUpdated: Boolean = false,
    val catalogVersion: Int = 1,
    val checkedAtMs: Long = 0L,
    val error: String? = null
)

data class GenerationProgress(
    val active: Boolean = false,
    val stage: String = "",
    val detail: String = "",
    val fraction: Float = 0f,
    val streamedPreview: String = "",
    val error: String? = null,
    val startedAtMs: Long = 0L,
    val canCancel: Boolean = true
)

data class StorageStats(
    val llmBytes: Long = 0L,
    val voiceEngineBytes: Long = 0L,
    val episodesBytes: Long = 0L,
    val freeDeviceBytes: Long = 0L
)

