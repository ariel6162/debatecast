package com.debatecast.app.engine

import com.debatecast.app.model.DialogueTurn
import com.debatecast.app.model.Episode
import com.debatecast.app.model.EpisodeStatus
import com.debatecast.app.model.GroundingStatus
import com.debatecast.app.model.HostScript
import com.debatecast.app.model.TurnType

data class ScriptCheck(
    val wordCount: Int,
    val issues: List<String>,
    val turnIssues: Map<String, List<String>>
) {
    val canApprove: Boolean get() = issues.isEmpty() && turnIssues.isEmpty()
}

object ScriptChecker {
    const val TARGET_WORDS = 750
    private val biography = Regex(
        """\b(?:born|grew up|raised in|graduated|married|founded|co-founded|won (?:a|an|the)|served as|""" +
            """studied at|worked (?:at|for)|my (?:childhood|parents|wife|husband|children|career|family)|""" +
            """I(?:['’]m| am) from|when I was|I (?:remember|invented|created|attended|met|wrote|lived|""" +
            """started|launched|won|built|was (?:a|an|in)))\b""",
        RegexOption.IGNORE_CASE
    )
    private val quotedSpeech = Regex("""["“”]|(?:^|\s)['‘].+?['’](?:\s|[.,!?]|$)""")
    private val reactions = setOf("yes", "no", "right", "exactly", "okay", "why", "how so", "go on", "i agree")

    fun check(episode: Episode): ScriptCheck {
        val issues = mutableListOf<String>()
        val turnIssues = mutableMapOf<String, List<String>>()
        val hosts = episode.speakerIds.zip(episode.speakerNames).toMap()
        if (hosts.size != 2 || episode.speakerIds.size != 2 || episode.includeHost) {
            issues += "Choose two distinct library hosts."
        }
        if (episode.hostScript?.syntheticLabel != HostScript.LABEL) {
            issues += "Missing synthetic voice disclosure. Re-draft the episode."
        }
        val phrases = episode.hostScript?.catchphrases.orEmpty().map(::words)
            .filter { it.isNotEmpty() }.distinct().sortedByDescending { it.size }
        val sources = episode.sources.associateBy { it.id }
        var lastSpeaker: String? = null
        var phraseCount = 0
        var wordCount = 0
        for (turn in episode.turns) {
            val errors = mutableListOf<String>()
            val tokens = words(turn.text)
            if (tokens.isEmpty()) errors += "Enter text."
            val cited = turn.sourceIds.mapNotNull { sources[it] }.filter { it.excerpt.isNotBlank() }
            if (cited.size != turn.sourceIds.size) errors += "Remove unknown citations."
            if (turn.isSpoken) {
                if (hosts[turn.speakerId] != turn.speakerName) errors += "Choose a host from this episode."
                if (turn.speakerId == lastSpeaker) errors += "Alternate hosts across spoken turns."
                lastSpeaker = turn.speakerId
                wordCount += tokens.size
                if (tokens.size > 100) errors += "Shorten this turn to 100 words or fewer."
                val hits = countPhrases(tokens, phrases)
                phraseCount += hits
                if (hits > 0 && phraseCount > 2) errors += "Use at most two catchphrases across both hosts."
            }
            when (turn.type) {
                TurnType.VERBATIM_QUOTE -> {
                    if (cited.none { turn.text.isNotBlank() && it.excerpt.contains(turn.text) }) {
                        errors += "Quote must match an exact substring of a cited excerpt."
                    }
                }
                TurnType.DIALOGUE -> {
                    // Require evidence conservatively. Only exempt unambiguous short reactions.
                    if (cited.isEmpty() && tokens.joinToString(" ") !in reactions) {
                        errors += "Cite a source for this dialogue."
                    }
                    if (quotedSpeech.containsMatchIn(turn.text)) {
                        errors += "Put quoted speech in a separate verbatim turn."
                    }
                    // Heuristic guard against invented personal history, not semantic fact checking.
                    for (sentence in turn.text.split(Regex("""[.!?\n]+"""))) {
                        val match = biography.find(sentence) ?: continue
                        val claim = sentence.substring(match.range.first).trim()
                        if (cited.none { it.speakerId == turn.speakerId && it.excerpt.contains(claim, ignoreCase = true) }) {
                            errors += "Unsupported biographical claim. Remove it or cite matching host evidence."
                            break
                        }
                    }
                }
                TurnType.DIRECTION -> Unit
            }
            if (errors.isNotEmpty()) turnIssues[turn.id] = errors
        }
        if (wordCount !in 700..800) issues += "Aim for 700–800 spoken words ($wordCount now)."
        return ScriptCheck(wordCount, issues, turnIssues)
    }

    // At each position prefer the longest candidate, so nested phrases count once.
    private fun countPhrases(tokens: List<String>, phrases: List<List<String>>): Int {
        var hits = 0
        var i = 0
        while (i < tokens.size) {
            val match = phrases.firstOrNull { phrase ->
                i + phrase.size <= tokens.size && tokens.subList(i, i + phrase.size) == phrase
            }
            if (match != null) hits++
            i += match?.size ?: 1
        }
        return hits
    }

    // Recompute annotations after every change. Invalid drafts remain editable,
    // but no previous audio or approval can carry over to the changed script.
    fun draft(episode: Episode, turns: List<DialogueTurn>): Episode {
        val draft = episode.copy(
            turns = turns,
            status = EpisodeStatus.SCRIPT_READY,
            audioPath = null,
            chaptersPath = null,
            loudnessLufs = null,
            durationMs = 0L
        )
        val report = check(draft)
        return draft.copy(turns = turns.map { turn ->
            val errors = report.turnIssues[turn.id].orEmpty()
            val status = when {
                errors.isNotEmpty() -> GroundingStatus.UNVERIFIED
                !turn.isSpoken -> GroundingStatus.HOST_TRANSITION
                turn.type == TurnType.VERBATIM_QUOTE -> GroundingStatus.VERIFIED
                else -> GroundingStatus.PARTIAL
            }
            turn.copy(
                startMs = 0L, endMs = 0L, groundingStatus = status,
                groundingScore = if (status == GroundingStatus.VERIFIED) 1f else 0f,
                groundingNote = errors.joinToString(" ")
            )
        })
    }
}
