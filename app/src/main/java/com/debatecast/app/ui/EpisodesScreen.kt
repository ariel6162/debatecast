package com.debatecast.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Forward10
import androidx.compose.material.icons.filled.Headphones
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Replay10
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.debatecast.app.model.Episode
import com.debatecast.app.model.EpisodeStatus
import com.debatecast.app.ui.theme.AnimatedWaveformBars
import com.debatecast.app.ui.theme.StudioAmber
import com.debatecast.app.ui.theme.StudioBorder
import com.debatecast.app.ui.theme.StudioCyan
import com.debatecast.app.ui.theme.StudioEmerald
import com.debatecast.app.ui.theme.StudioObsidian
import com.debatecast.app.ui.theme.StudioRose
import com.debatecast.app.ui.theme.StudioSurface
import com.debatecast.app.ui.theme.StudioSurfaceElevated
import com.debatecast.app.ui.theme.StudioTextSecondary
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun EpisodesScreen(
    vm: DebateViewModel,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val episodes by vm.episodes.collectAsState()
    val playback by vm.playbackState.collectAsState()
    val figures by vm.figures.collectAsState()
    val hosts by vm.hosts.collectAsState()
    val colorBySpeaker = remember(figures, hosts) {
        buildMap {
            figures.forEach { put(it.id, Color(it.accentColorHex)) }
            hosts.forEach { put(it.id, Color(it.accentColorHex)) }
        }
    }

    var searchQuery by remember { mutableStateOf("") }
    var filterMode by remember { mutableStateOf("All") }
    var pendingDeleteEpisode by remember { mutableStateOf<Episode?>(null) }

    if (episodes.isEmpty()) {
        Box(
            modifier = modifier.fillMaxSize(),
            contentAlignment = Alignment.Center
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier.padding(32.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(72.dp)
                        .clip(CircleShape)
                        .background(StudioAmber.copy(alpha = 0.14f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        Icons.Default.Headphones,
                        contentDescription = null,
                        tint = StudioAmber,
                        modifier = Modifier.size(36.dp)
                    )
                }
                Spacer(Modifier.height(16.dp))
                Text("No Episodes Yet", style = MaterialTheme.typography.titleLarge)
                Spacer(Modifier.height(6.dp))
                Text(
                    "Pick 2 or more voices in the Studio tab, enter any debate topic, review the sourced script, and voice your first episode.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = StudioTextSecondary
                )
            }
        }
        return
    }

    val filteredEpisodes = remember(episodes, searchQuery, filterMode) {
        val q = searchQuery.trim().lowercase()
        episodes.filter { ep ->
            val modeOk = when (filterMode) {
                "Voiced" -> ep.status == EpisodeStatus.VOICED
                "Drafts" -> ep.status != EpisodeStatus.VOICED
                else -> true
            }
            val qOk = q.isEmpty() ||
                ep.title.lowercase().contains(q) ||
                ep.topic.lowercase().contains(q) ||
                ep.speakerNames.any { it.lowercase().contains(q) }
            modeOk && qOk
        }
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Search & Filter Header
        if (episodes.size >= 2) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = searchQuery,
                        onValueChange = { searchQuery = it },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        placeholder = { Text("Search episodes, topics, or speakers...") },
                        leadingIcon = { Icon(Icons.Default.Search, contentDescription = null, tint = StudioTextSecondary, modifier = Modifier.size(18.dp)) },
                        trailingIcon = {
                            if (searchQuery.isNotEmpty()) {
                                IconButton(onClick = { searchQuery = "" }) {
                                    Icon(Icons.Default.Close, contentDescription = "Clear", modifier = Modifier.size(18.dp))
                                }
                            }
                        },
                        shape = RoundedCornerShape(12.dp),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = StudioAmber,
                            unfocusedBorderColor = StudioBorder,
                            focusedContainerColor = StudioSurface,
                            unfocusedContainerColor = StudioSurface
                        )
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf("All", "Voiced", "Drafts").forEach { mode ->
                            FilterChip(
                                selected = filterMode == mode,
                                onClick = { filterMode = mode },
                                label = { Text(mode) },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = StudioAmber.copy(alpha = 0.16f),
                                    selectedLabelColor = StudioAmber
                                )
                            )
                        }
                    }
                }
            }
        }

        items(filteredEpisodes, key = { it.id }) { ep ->
            val isThisPlaying = playback.episodeId == ep.id && playback.isPlaying
            val dateStr = remember(ep.createdAtMs) {
                SimpleDateFormat("MMM d, yyyy • HH:mm", Locale.US).format(Date(ep.createdAtMs))
            }
            val lufsTag = ep.loudnessLufs?.let { lufs ->
                String.format(Locale.US, " • %.1f LUFS", lufs)
            }.orEmpty()
            Card(
                colors = CardDefaults.cardColors(containerColor = StudioSurface),
                border = BorderStroke(
                    if (playback.episodeId == ep.id) 1.5.dp else 1.dp,
                    if (playback.episodeId == ep.id) StudioAmber else StudioBorder
                ),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.clickable {
                    if (ep.status == EpisodeStatus.VOICED && ep.audioPath != null) {
                        vm.openPlayer(ep.id)
                    } else {
                        vm.openScriptReview(ep.id)
                    }
                }
            ) {
                Column(modifier = Modifier.padding(14.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.Top
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Surface(
                                    color = if (ep.status == EpisodeStatus.VOICED) {
                                        StudioEmerald.copy(alpha = 0.16f)
                                    } else {
                                        StudioAmber.copy(alpha = 0.16f)
                                    },
                                    shape = RoundedCornerShape(6.dp)
                                ) {
                                    Text(
                                        if (ep.status == EpisodeStatus.VOICED) {
                                            "VOICED • ${formatMs(ep.durationMs)}$lufsTag"
                                        } else {
                                            "SCRIPT DRAFT"
                                        },
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (ep.status == EpisodeStatus.VOICED) StudioEmerald else StudioAmber,
                                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
                                    )
                                }
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    dateStr,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = StudioTextSecondary
                                )
                            }
                            Spacer(Modifier.height(6.dp))
                            Surface(
                                color = StudioAmber.copy(alpha = 0.12f),
                                border = BorderStroke(1.dp, StudioAmber.copy(alpha = 0.35f)),
                                shape = RoundedCornerShape(8.dp)
                            ) {
                                Text(
                                    ep.effectiveSyntheticLabel,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = StudioAmber,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                                )
                            }
                            Spacer(Modifier.height(6.dp))
                            Text(
                                ep.title,
                                style = MaterialTheme.typography.titleMedium,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                            if (ep.topic.isNotBlank() && !ep.topic.equals(ep.title, ignoreCase = true)) {
                                Spacer(Modifier.height(2.dp))
                                Text(
                                    "Topic: ${ep.topic}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = StudioTextSecondary,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Spacer(Modifier.height(6.dp))
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                ep.speakerIds.zip(ep.speakerNames).forEach { (sid, sname) ->
                                    val c = colorBySpeaker[sid] ?: StudioCyan
                                    Surface(
                                        shape = RoundedCornerShape(12.dp),
                                        color = c.copy(alpha = 0.14f)
                                    ) {
                                        Text(
                                            sname,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = c,
                                            maxLines = 1,
                                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                                        )
                                    }
                                }
                            }
                        }

                        IconButton(onClick = { pendingDeleteEpisode = ep }) {
                            Icon(
                                Icons.Default.Delete,
                                contentDescription = "Delete episode",
                                tint = StudioRose.copy(alpha = 0.75f)
                            )
                        }
                    }

                    Spacer(Modifier.height(12.dp))
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (ep.status == EpisodeStatus.VOICED && ep.audioPath != null) {
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = StudioAmber,
                                modifier = Modifier.clickable {
                                    if (playback.episodeId == ep.id) {
                                        vm.togglePlayPause()
                                    } else {
                                        vm.playEpisode(ep)
                                        vm.openPlayer(ep.id)
                                    }
                                }
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(
                                        if (isThisPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                                        contentDescription = null,
                                        tint = Color(0xFF0F172A),
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Spacer(Modifier.width(4.dp))
                                    Text(
                                        if (isThisPlaying) "Pause" else "Play",
                                        color = Color(0xFF0F172A),
                                        fontWeight = FontWeight.Bold,
                                        style = MaterialTheme.typography.labelMedium
                                    )
                                }
                            }

                            OutlinedButton(
                                onClick = {
                                    vm.buildShareAudioIntent(ep)?.let { context.startActivity(it) }
                                },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                            ) {
                                Icon(
                                    Icons.Default.Share,
                                    contentDescription = "Share podcast audio",
                                    tint = StudioCyan,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(Modifier.width(4.dp))
                                Text("Share", style = MaterialTheme.typography.labelMedium, color = StudioCyan)
                            }
                        }

                        OutlinedButton(
                            onClick = { vm.openScriptReview(ep.id) },
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                        ) {
                            Icon(Icons.Default.Description, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(
                                if (ep.status == EpisodeStatus.VOICED) "Script" else "Review & Voice",
                                style = MaterialTheme.typography.labelMedium
                            )
                        }
                    }
                }
            }
        }
    }

    // Guarded Episode Delete Confirmation
    pendingDeleteEpisode?.let { ep ->
        AlertDialog(
            onDismissRequest = { pendingDeleteEpisode = null },
            containerColor = StudioSurface,
            title = { Text("Delete Episode?") },
            text = {
                Text(
                    "Remove \"${ep.title}\" and its local audio file? This cannot be undone.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = StudioTextSecondary
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        vm.deleteEpisode(ep.id)
                        pendingDeleteEpisode = null
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = StudioRose)
                ) {
                    Text("Delete", color = Color(0xFF1F0A0F), fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDeleteEpisode = null }) { Text("Cancel") }
            }
        )
    }
}

@Composable
fun EpisodePlayerScreen(
    episode: Episode,
    vm: DebateViewModel,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val playback by vm.playbackState.collectAsState()
    val figures by vm.figures.collectAsState()
    val hosts by vm.hosts.collectAsState()
    val colorBySpeaker = remember(figures, hosts) {
        buildMap {
            figures.forEach { put(it.id, Color(it.accentColorHex)) }
            hosts.forEach { put(it.id, Color(it.accentColorHex)) }
        }
    }
    val chaptersSidecar = remember(episode.id, episode.chaptersPath) {
        vm.loadEpisodeChapters(episode)
    }
    val isCurrent = playback.episodeId == episode.id
    val positionMs = if (isCurrent) playback.positionMs else 0L
    val durationMs = if (isCurrent && playback.durationMs > 0L) playback.durationMs else episode.durationMs.coerceAtLeast(1L)
    val activeIdx = if (isCurrent) playback.activeTurnIndex else -1
    val activeTurn = episode.turns.getOrNull(activeIdx)
    val activeSpeakerColor = activeTurn?.let {
        if (it.speakerId == "host") StudioAmber else colorBySpeaker[it.speakerId] ?: StudioCyan
    } ?: StudioAmber

    val listState = rememberLazyListState()
    LaunchedEffect(activeIdx) {
        if (activeIdx >= 0 && activeIdx < episode.turns.size && isCurrent && playback.isPlaying) {
            listState.animateScrollToItem(index = activeIdx, scrollOffset = -80)
        }
    }

    BackHandler {
        onBack()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(StudioObsidian)
            .systemBarsPadding()
    ) {
        // Header
        Surface(color = StudioSurface) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(episode.effectiveSyntheticLabel, style = MaterialTheme.typography.labelSmall, color = StudioAmber)
                    Text(episode.title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                IconButton(onClick = {
                    vm.buildShareAudioIntent(episode)?.let { context.startActivity(it) }
                }) {
                    Icon(Icons.Default.Share, contentDescription = "Share Audio", tint = StudioCyan)
                }
                OutlinedButton(
                    onClick = { vm.openScriptReview(episode.id) },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                ) {
                    Text("Sources", style = MaterialTheme.typography.labelMedium)
                }
            }
        }

        // Broadcast Player Hero Card
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            colors = CardDefaults.cardColors(containerColor = Color.Transparent),
            border = BorderStroke(1.dp, activeSpeakerColor.copy(alpha = 0.45f)),
            shape = RoundedCornerShape(20.dp)
        ) {
            Column(
                modifier = Modifier
                    .background(
                        Brush.verticalGradient(
                            listOf(activeSpeakerColor.copy(alpha = 0.14f), StudioSurface)
                        )
                    )
                    .padding(16.dp)
            ) {
                // Live Speaker Hero Row
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            if (isCurrent && playback.isPlaying) "ON AIR" else "READY TO PLAY",
                            style = MaterialTheme.typography.labelSmall,
                            color = activeSpeakerColor,
                            fontWeight = FontWeight.Bold
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            activeTurn?.speakerName ?: episode.speakerNames.joinToString(if (episode.hostScript != null) " & " else " vs. "),
                            style = MaterialTheme.typography.titleLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    AnimatedWaveformBars(
                        active = isCurrent && playback.isPlaying,
                        color = activeSpeakerColor,
                        barCount = 6,
                        maxHeight = 26.dp
                    )
                }

                Spacer(Modifier.height(10.dp))

                Slider(
                    value = (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f),
                    onValueChange = { frac ->
                        if (!isCurrent) vm.playEpisode(episode, (frac * durationMs).toLong())
                        else vm.seekTo((frac * durationMs).toLong())
                    },
                    colors = SliderDefaults.colors(
                        thumbColor = StudioAmber,
                        activeTrackColor = StudioAmber,
                        inactiveTrackColor = StudioSurfaceElevated
                    )
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(formatMs(positionMs), style = MaterialTheme.typography.labelMedium, color = StudioTextSecondary)
                    Text("-${formatMs((durationMs - positionMs).coerceAtLeast(0L))}", style = MaterialTheme.typography.labelMedium, color = StudioTextSecondary)
                }

                Spacer(Modifier.height(10.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val speeds = listOf(0.85f, 1.0f, 1.25f, 1.5f)
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = StudioSurfaceElevated,
                        border = BorderStroke(1.dp, StudioBorder),
                        modifier = Modifier.clickable {
                            val nextIdx = (speeds.indexOfFirst { kotlin.math.abs(it - playback.speed) < 0.05f } + 1) % speeds.size
                            vm.setPlaybackSpeed(speeds[nextIdx])
                        }
                    ) {
                        Text(
                            "${playback.speed}x",
                            style = MaterialTheme.typography.labelMedium,
                            color = StudioAmber,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp)
                        )
                    }

                    IconButton(onClick = { vm.skipBy(-15_000L) }) {
                        Icon(Icons.Default.Replay10, contentDescription = "Back 15s", modifier = Modifier.size(30.dp))
                    }

                    Box(
                        modifier = Modifier
                            .size(60.dp)
                            .clip(CircleShape)
                            .background(StudioAmber)
                            .clickable {
                                if (isCurrent) vm.togglePlayPause() else vm.playEpisode(episode)
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            if (isCurrent && playback.isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                            contentDescription = "Play/Pause",
                            tint = Color(0xFF0F172A),
                            modifier = Modifier.size(34.dp)
                        )
                    }

                    IconButton(onClick = { vm.skipBy(15_000L) }) {
                        Icon(Icons.Default.Forward10, contentDescription = "Forward 15s", modifier = Modifier.size(30.dp))
                    }

                    IconButton(
                        onClick = {
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            cm.setPrimaryClip(
                                ClipData.newPlainText(episode.title, vm.formatTranscriptForShare(episode))
                            )
                            vm.showMessage("Transcript & sources copied.")
                        }
                    ) {
                        Icon(Icons.Default.ContentCopy, contentDescription = "Copy transcript", tint = StudioTextSecondary, modifier = Modifier.size(20.dp))
                    }
                }
            }
        }

        // Chapters jump strip (from Stage 3 chapters sidecar JSON)
        val chapters = chaptersSidecar?.chapters.orEmpty()
        if (chapters.isNotEmpty()) {
            LazyRow(
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(chapters) { ch ->
                    val isActiveChapter = isCurrent && positionMs >= ch.startMs && positionMs < ch.endMs
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = if (isActiveChapter) StudioAmber.copy(alpha = 0.2f) else StudioSurface,
                        border = BorderStroke(1.dp, if (isActiveChapter) StudioAmber else StudioBorder),
                        modifier = Modifier.clickable {
                            vm.playEpisode(episode, ch.startMs)
                        }
                    ) {
                        Text(
                            "${formatMs(ch.startMs)} • ${ch.title}",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (isActiveChapter) StudioAmber else StudioTextSecondary,
                            maxLines = 1,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                        )
                    }
                }
            }
        }

        // Synced Live Transcript (auto-scrolls + tap any line to jump!)
        Text(
            "Synced Transcript • Tap any line to jump",
            style = MaterialTheme.typography.labelMedium,
            color = StudioTextSecondary,
            modifier = Modifier.padding(horizontal = 18.dp, vertical = 4.dp)
        )
        LazyColumn(
            state = listState,
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            itemsIndexed(episode.turns, key = { _, t -> t.id }) { idx, turn ->
                val isActive = idx == activeIdx
                val spkColor = colorBySpeaker[turn.speakerId] ?: StudioCyan
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = if (isActive) StudioSurfaceElevated else StudioSurface,
                    border = BorderStroke(
                        if (isActive) 1.5.dp else 1.dp,
                        if (isActive) StudioAmber else StudioBorder
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = turn.isSpoken) {
                            vm.playEpisode(episode, turn.startMs)
                        }
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                turn.speakerName,
                                style = MaterialTheme.typography.titleSmall,
                                color = if (turn.speakerId == "host") StudioTextSecondary else spkColor
                            )
                            Text(
                                if (turn.isSpoken) formatMs(turn.startMs) else "",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (isActive) StudioAmber else StudioTextSecondary
                            )
                        }
                        Spacer(Modifier.height(4.dp))
                        if (episode.hostScript != null) {
                            Text(turn.type.label, style = MaterialTheme.typography.labelMedium, color = StudioCyan)
                        }
                        Text(turn.text, style = MaterialTheme.typography.bodyLarge)
                        if (turn.sourceIds.isNotEmpty()) {
                            Spacer(Modifier.height(5.dp))
                            Text(
                                "Sources: ${turn.sourceIds.joinToString(", ")}",
                                style = MaterialTheme.typography.labelSmall,
                                color = StudioCyan
                            )
                        }
                    }
                }
            }
        }
    }
}

fun formatMs(ms: Long): String {
    val totalSec = (ms / 1000L).coerceAtLeast(0L)
    val min = totalSec / 60L
    val sec = totalSec % 60L
    return String.format(Locale.US, "%d:%02d", min, sec)
}
