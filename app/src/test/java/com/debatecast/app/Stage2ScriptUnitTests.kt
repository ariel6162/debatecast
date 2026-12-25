package com.debatecast.app

import com.debatecast.app.data.EpisodeRepository
import com.debatecast.app.data.HostRepository
import com.debatecast.app.engine.HostScriptWriter
import com.debatecast.app.engine.ScriptChecker
import com.debatecast.app.engine.StyleProfiler
import com.debatecast.app.engine.TypedScriptParser
import com.debatecast.app.model.DialogueTurn
import com.debatecast.app.model.DuoFormatProfile
import com.debatecast.app.model.Episode
import com.debatecast.app.model.EpisodeStatus
import com.debatecast.app.model.GroundingStatus
import com.debatecast.app.model.HostProfile
import com.debatecast.app.model.HostScript
import com.debatecast.app.model.HostStyleProfile
import com.debatecast.app.model.SourceFact
import com.debatecast.app.model.TurnType
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class Stage2ScriptUnitTests {
    private val hosts = listOf(HostProfile("Q1", "Jo", "jo"), HostProfile("Q2", "Kay", "kay"))
    private val sources = listOf(
        SourceFact("S1", "Q1", "Jo", "Wikiquote", "Interview", "https://example.org/1",
            "Here we go. The river flows through the valley. What comes next?"),
        SourceFact("S2", "topic", "Topic", "Wikipedia", "Rivers", "https://example.org/2",
            "Runoff collects in streams.")
    )
    private val turns = List(15) { i ->
        val host = hosts[i % 2]
        DialogueTurn("t$i", host.id, host.displayName, "river ".repeat(50).trim(), listOf("S1"))
    }
    private val episode = Episode(
        "ep", "Rivers", "Water", 0L, hosts.map { it.id }, hosts.map { it.displayName },
        includeHost = false, sources = sources, turns = turns,
        hostScript = HostScript(HostScript.LABEL, listOf("Here we go", "We go", "Good point"))
    )

    private fun withFirst(turn: DialogueTurn) = episode.copy(turns = listOf(turn) + turns.drop(1))
    private fun errors(turn: DialogueTurn) = ScriptChecker.check(withFirst(turn)).turnIssues[turn.id].orEmpty()

    @Test
    fun `typed parser preserves quotes directions and source ids`() {
        val parsed = TypedScriptParser.parse("""
            {"title":"Rivers","turns":[
              {"type":"DIALOGUE","speaker":"A","text":"Runoff collects in streams.","sourceIds":["[S2]"]},
              {"type":"DIRECTION","text":"Brief pause."},
              {"type":"VERBATIM_QUOTE","speaker":"B","text":"The river flows through the valley.","sourceIds":["S1"]}
            ]}
        """.trimIndent(), hosts)
        assertEquals("Rivers", parsed.title)
        assertEquals(listOf("S2"), parsed.turns.first().sourceIds)
        assertEquals(TurnType.DIRECTION, parsed.turns[1].type)
        assertEquals(TurnType.VERBATIM_QUOTE, parsed.turns.last().type)
        assertEquals("The river flows through the valley.", parsed.turns.last().text)
        val draft = ScriptChecker.draft(episode, parsed.turns)
        assertEquals(listOf("Q1", "Q2"), draft.spokenTurns.map { it.speakerId })
        assertEquals(10, ScriptChecker.check(draft).wordCount)
        assertEquals(GroundingStatus.VERIFIED, draft.turns.last().groundingStatus)
        assertEquals(draft, Json.decodeFromString<Episode>(Json.encodeToString(draft)))
        val shared = EpisodeRepository.formatTranscriptForShare(draft)
        assertTrue(shared.contains(HostScript.LABEL))
        assertTrue(shared.contains("Verbatim quote"))
        assertTrue(shared.contains("Imagined dialogue"))
    }

    @Test
    fun `no fallback to dialogue or first speaker for malformed output`() {
        listOf(
            """{"speaker":"A","text":"missing type"}""",
            """{"speaker":"A","type":"QUOTE","text":"bad type"}""",
            """{"speaker":"Guest","type":"DIALOGUE","text":"unknown speaker"}"""
        ).forEach { row ->
            assertThrows(IllegalArgumentException::class.java) {
                TypedScriptParser.parse("""{"turns":[$row]}""", hosts)
            }
        }
    }

    @Test
    fun `fake quotes wrong citations and edited quotes block approval`() {
        val real = turns.first().copy(type = TurnType.VERBATIM_QUOTE, text = "The river flows through the valley.")
        assertTrue(ScriptChecker.check(withFirst(real)).canApprove)
        listOf(
            real.copy(text = "The river flows through the city."),
            real.copy(text = "the river flows through the valley."),
            real.copy(text = "Here we go. What comes next?"),
            real.copy(sourceIds = listOf("S2")),
            real.copy(sourceIds = listOf("S1", "S99")),
            real.copy(sourceIds = emptyList()),
            real.copy(text = ""),
            real.copy(type = TurnType.DIALOGUE, text = "She said “a fake quote”.")
        ).forEach { fake ->
            assertTrue(errors(fake).isNotEmpty())
            assertFalse(ScriptChecker.check(withFirst(fake)).canApprove)
        }
    }

    @Test
    fun `claims require real citations and invented biography is flagged even with a citation`() {
        val claim = turns.first().copy(text = "Runoff collects in streams.")
        assertTrue(errors(claim.copy(sourceIds = emptyList())).isNotEmpty())
        assertTrue(errors(claim.copy(sourceIds = listOf("S7"))).isNotEmpty())
        assertTrue(errors(claim.copy(text = "I was born in Glasgow in 1981.")).any { "biographical" in it })
        assertTrue(errors(claim.copy(text = "Exactly!", sourceIds = emptyList())).isEmpty())
    }

    @Test
    fun `length boundaries alternation and disclosure are required`() {
        assertTrue(ScriptChecker.check(episode).canApprove)
        assertTrue(ScriptChecker.check(episode.copy(turns = turns.dropLast(1))).canApprove)
        assertTrue(ScriptChecker.check(withFirst(turns.first().copy(text = "river ".repeat(100)))).canApprove)
        assertFalse(ScriptChecker.check(episode.copy(turns = turns.dropLast(2))).canApprove)
        assertFalse(ScriptChecker.check(withFirst(turns.first().copy(text = "river ".repeat(101)))).canApprove)
        assertFalse(ScriptChecker.check(episode.copy(hostScript = HostScript("", emptyList()))).canApprove)
        val cue = DialogueTurn("cue", "", "Direction", "wait ".repeat(120), type = TurnType.DIRECTION)
        val withCue = episode.copy(turns = listOf(turns.first(), cue) + turns.drop(1))
        assertEquals(750, ScriptChecker.check(withCue).wordCount)
        assertTrue(ScriptChecker.check(withCue).canApprove)
        val repeated = withCue.copy(turns = listOf(turns.first(), cue) + turns.drop(2))
        assertFalse(ScriptChecker.check(repeated).canApprove)
    }

    @Test
    fun `catchphrase cap is combined across speakers and tolerant of punctuation`() {
        val two = turns.toMutableList()
        two[0] = two[0].copy(text = "HERE, we go! " + two[0].text)
        two[1] = two[1].copy(text = "Good point! " + two[1].text)
        assertTrue(ScriptChecker.check(episode.copy(turns = two)).canApprove)
        two[1] = two[1].copy(text = "Here we go. " + two[1].text)
        assertFalse(ScriptChecker.check(episode.copy(turns = two)).canApprove)
        assertTrue(errors(turns.first().copy(text = "Good point! ".repeat(3))).any { "catchphrases" in it })
    }

    @Test
    fun `style metrics use lines questions and recurring phrases downweighted by background`() {
        val fixture = listOf("Jo: Look closer now.\nJo: Look closer please?\nJo: Blue rivers flow.\nJo: Blue rivers change.")
        val metrics = StyleProfiler.metrics(fixture, listOf("Blue rivers everywhere"))
        assertEquals(3.0, metrics.averageTurnWords, 0.001)
        assertEquals(0.25, metrics.questionRate, 0.001)
        assertEquals(listOf("look closer", "blue rivers"), metrics.catchphrases)
        assertEquals(0.0, StyleProfiler.metrics(emptyList()).averageTurnWords, 0.001)
        assertEquals(0.5, StyleProfiler.metrics(listOf("What's next? Let's explore.")).questionRate, 0.001)
    }

    @Test
    fun `one distillation is cached across repository reloads and deletion cannot be undone`() = runBlocking {
        val dir = Files.createTempDirectory("host-style").toFile()
        try {
            val host = hosts.first().copy(showNotesSnippets = listOf("Cold open, then mailbag"))
            val repo = HostRepository(dir)
            repo.saveHost(host)
            val profiled = StyleProfiler.profile(host, sources) { _, prompt ->
                assertTrue(prompt.contains("Cold open"))
                assertTrue(prompt.contains("The river flows"))
                """{"delivery":"direct","interplay":"ask follow-ups","segments":["open","mailbag"]}"""
            }
            repo.cacheStyle(host, profiled)
            val reloaded = HostRepository(dir).getHost(host.id)!!
            assertEquals(profiled, reloaded)
            assertEquals(profiled, StyleProfiler.profile(reloaded, sources) { _, _ -> error("unexpected inference") })
            repo.deleteHost(host.id)
            assertThrows(IllegalStateException::class.java) { repo.cacheStyle(host, profiled) }
            assertTrue(repo.hosts.value.isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `three section draft uses profiles keeps speakers alternating and stores combined cap`() = runBlocking {
        val styled = hosts.mapIndexed { i, host ->
            host.copy(
                styleProfile = HostStyleProfile(40.0, 0.25, listOf(if (i == 0) "here we go" else "good point"), "warm"),
                duoFormatProfile = DuoFormatProfile("follow up", listOf("intro", "discussion"))
            )
        }
        val sections = mutableListOf<Int>()
        var i = 0
        val writer = HostScriptWriter(styled) { _, prompt ->
            assertTrue(prompt.contains("warm") && prompt.contains("follow up"))
            assertTrue(prompt.contains("Start with ${if (i % 2 == 0) "A" else "B"}."))
            val rows = List(5) {
                val speaker = if (i++ % 2 == 0) "A" else "B"
                """{"type":"DIALOGUE","speaker":"$speaker","text":"${"river ".repeat(50)}","sourceIds":["S1"]}"""
            }
            """{"title":"River stories","turns":[${rows.joinToString()}]}"""
        }
        val draft = writer.draft(episode.copy(hostScript = null, turns = emptyList())) { sections += it }
        assertEquals(listOf(1, 2, 3), sections)
        assertEquals(HostScript(HostScript.LABEL, listOf("here we go", "good point")), draft.hostScript)
        assertEquals(750, ScriptChecker.check(draft).wordCount)
        assertTrue(ScriptChecker.check(draft).canApprove)
        assertEquals(EpisodeStatus.SCRIPT_READY, draft.status)
        assertEquals(null, draft.audioPath)
    }

    @Test
    fun `single turn regeneration retains ids neighbors and evidence while invalidating audio`() = runBlocking {
        val original = ScriptChecker.draft(episode, turns).copy(
            status = EpisodeStatus.VOICED, durationMs = 500L, audioPath = "prior.m4a"
        )
        val writer = HostScriptWriter(hosts) { _, prompt ->
            assertTrue(prompt.contains("Runoff"))
            """{"turns":[{"type":"DIALOGUE","speaker":"B","text":"Runoff collects in streams.","sourceIds":["S2"]}]}"""
        }
        val changed = writer.regenerate(original, "t1")
        assertEquals("t1", changed.turns[1].id)
        assertEquals(listOf("S2"), changed.turns[1].sourceIds)
        assertEquals(original.turns.filter { it.id != "t1" }, changed.turns.filter { it.id != "t1" })
        assertEquals(original.sources, changed.sources)
        assertEquals(EpisodeStatus.SCRIPT_READY, changed.status)
        assertEquals(null, changed.audioPath)
        assertTrue(ScriptChecker.check(changed).canApprove)
    }

    @Test
    fun `legacy debate json still decodes without host review rules`() {
        val old = Json.decodeFromString<Episode>("""{"id":"old","title":"Title","topic":"Topic","createdAtMs":1,
            "speakerIds":["a","b"],"speakerNames":["A","B"],
            "turns":[{"id":"1","speakerId":"a","speakerName":"A","text":"Hello!"}]}""")
        assertEquals(null, old.hostScript)
        assertEquals(TurnType.DIALOGUE, old.turns.single().type)
        assertTrue(EpisodeRepository.formatTranscriptForShare(old).contains("A: Hello!"))
    }
}
