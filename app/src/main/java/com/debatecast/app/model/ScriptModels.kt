package com.debatecast.app.model

import kotlinx.serialization.Serializable

@Serializable
data class HostStyleProfile(
    val averageTurnWords: Double,
    val questionRate: Double,
    val catchphrases: List<String>,
    val delivery: String
)

// Each host's preferred two-person format, reusable with different partners.
@Serializable
data class DuoFormatProfile(val interplay: String, val segments: List<String>)

@Serializable
enum class TurnType(val label: String) {
    DIALOGUE("Imagined dialogue"),
    VERBATIM_QUOTE("Verbatim quote"),
    DIRECTION("Direction • silent")
}

@Serializable
data class HostScript(
    val syntheticLabel: String,
    val catchphrases: List<String>
) {
    companion object {
        const val LABEL = "AI-generated voices • Imagined conversation"
    }
}
