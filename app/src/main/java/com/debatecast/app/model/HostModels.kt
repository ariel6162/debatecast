package com.debatecast.app.model

import kotlinx.serialization.Serializable

@Serializable
data class WikidataCandidate(
    val qid: String,
    val label: String,
    val description: String = "",
    val occupation: String = "",
    val aliases: List<String> = emptyList(),
    val wikipediaTitle: String = "",
    val isHuman: Boolean = true
)

@Serializable
enum class HostVerificationStatus {
    VERIFIED_AUTO,
    VERIFIED_CATALOG,
    VERIFIED_EAR_CHECK,
    NEEDS_EAR_CHECK,
    UNVERIFIED
}

@Serializable
enum class SampleSourceKind {
    CATALOG_CACHE,
    PODCAST_RSS,
    WIKIMEDIA,
    INTERNET_ARCHIVE,
    LOCAL_FILE
}

@Serializable
data class VoiceProvenance(
    val sourceId: String,
    val sourceKind: SampleSourceKind,
    val sourceTitle: String,
    val sourceUrl: String,
    val feedUrl: String? = null,
    val clipStartSec: Float = 0f,
    val clipEndSec: Float = 0f,
    val byteStart: Long = 0L,
    val byteEnd: Long = 0L,
    val snrDb: Float = 0f,
    val harvestedAtMs: Long = 0L
)

@Serializable
data class VerifiedReferenceClip(
    val clipId: String,
    val wavPath: String,
    val durationSec: Float,
    val sampleTranscript: String = "",
    val provenance: VoiceProvenance,
    val clusterSimilarity: Float = 1.0f
)

@Serializable
data class HostProfile(
    val id: String,
    val displayName: String,
    val normalizedName: String,
    val wikidataQid: String? = null,
    val description: String = "",
    val occupation: String = "",
    val wikipediaTitle: String = "",
    val wikiquoteTitle: String = "",
    val accentColorHex: Long = 0xFFF59E0BL,
    val verificationStatus: HostVerificationStatus = HostVerificationStatus.UNVERIFIED,
    val verificationNote: String = "",
    val verificationConfidence: Float = 0f,
    val referenceClips: List<VerifiedReferenceClip> = emptyList(),
    val speakerEmbedding: List<Float> = emptyList(),
    val embeddingModelId: String = "",
    val provenance: List<VoiceProvenance> = emptyList(),
    val rssFeedUrls: List<String> = emptyList(),
    val showNotesSnippets: List<String> = emptyList(),
    val syntheticVoiceLabel: String = "Synthetic AI voice clone (personal use)",
    val createdAtMs: Long = 0L,
    val updatedAtMs: Long = 0L,
    val styleProfile: HostStyleProfile? = null,
    val duoFormatProfile: DuoFormatProfile? = null
) {
    val primaryClipPath: String?
        get() = referenceClips.firstOrNull()?.wavPath

    val isVerified: Boolean
        get() = verificationStatus == HostVerificationStatus.VERIFIED_AUTO ||
            verificationStatus == HostVerificationStatus.VERIFIED_CATALOG ||
            verificationStatus == HostVerificationStatus.VERIFIED_EAR_CHECK
}

data class EarCheckCandidate(
    val candidateId: String,
    val clusterId: Int,
    val fullWavPath: String,
    val previewWavPath: String,
    val durationSec: Float,
    val snrDb: Float,
    val provenance: VoiceProvenance,
    val embedding: List<Float> = emptyList(),
    val clusterSize: Int = 1,
    val distinctSourceCount: Int = 1,
    val clusterAvgCosine: Float = 0f
)

data class EarCheckSession(
    val hostKey: String,
    val displayName: String,
    val candidateEntity: WikidataCandidate?,
    val reason: String,
    val candidates: List<EarCheckCandidate>,
    val embeddingModelId: String = "",
    val rssFeedUrls: List<String> = emptyList(),
    val showNotesSnippets: List<String> = emptyList(),
    val allProvenance: List<VoiceProvenance> = emptyList()
)

enum class HostCreationStep {
    IDLE,
    SEARCHING_WIKIDATA,
    DISAMBIGUATING,
    HARVESTING,
    VERIFYING,
    EAR_CHECK_REQUIRED,
    ERROR
}

data class HostCreationUiState(
    val step: HostCreationStep = HostCreationStep.IDLE,
    val query: String = "",
    val statusDetail: String = "",
    val progressFraction: Float = 0f,
    val wikidataCandidates: List<WikidataCandidate> = emptyList(),
    val earCheckSession: EarCheckSession? = null,
    val errorMessage: String? = null
)

object HostKeyUtil {
    fun normalizeName(name: String): String =
        name.trim()
            .lowercase()
            .replace(Regex("[^a-z0-9]+"), "_")
            .trim('_')

    fun hostKeyFor(wikidataQid: String?, displayName: String): String {
        val cleanQid = wikidataQid?.trim()?.uppercase()
        if (!cleanQid.isNullOrBlank() && Regex("^Q\\d+$").matches(cleanQid)) {
            return cleanQid
        }
        return "name_${normalizeName(displayName)}"
    }

    private val PALETTE = listOf(
        0xFFF59E0BL,
        0xFF22D3EEL,
        0xFFA78BFAL,
        0xFF34D399L,
        0xFFFB7185L,
        0xFF60A5FAL
    )

    fun accentColorFor(key: String): Long =
        PALETTE[kotlin.math.abs(key.hashCode()) % PALETTE.size]
}
