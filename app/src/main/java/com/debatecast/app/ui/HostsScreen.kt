package com.debatecast.app.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Hearing
import androidx.compose.material.icons.filled.PersonAdd
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Verified
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.debatecast.app.model.EarCheckCandidate
import com.debatecast.app.model.EarCheckSession
import com.debatecast.app.model.HostCreationStep
import com.debatecast.app.model.HostProfile
import com.debatecast.app.model.HostVerificationStatus
import com.debatecast.app.model.SampleSourceKind
import com.debatecast.app.model.WikidataCandidate
import com.debatecast.app.ui.theme.AnimatedWaveformBars
import com.debatecast.app.ui.theme.StudioAmber
import com.debatecast.app.ui.theme.StudioBorder
import com.debatecast.app.ui.theme.StudioCyan
import com.debatecast.app.ui.theme.StudioEmerald
import com.debatecast.app.ui.theme.StudioRose
import com.debatecast.app.ui.theme.StudioSurface
import com.debatecast.app.ui.theme.StudioSurfaceElevated
import com.debatecast.app.ui.theme.StudioTextSecondary
import java.util.Locale

@Composable
fun HostsScreen(
    vm: DebateViewModel,
    modifier: Modifier = Modifier
) {
    val hosts by vm.hosts.collectAsState()
    val creationState by vm.hostCreationState.collectAsState()
    val playback by vm.playbackState.collectAsState()

    var newHostName by remember { mutableStateOf("") }
    var libraryFilter by remember { mutableStateOf("") }
    var deleteCandidate by remember { mutableStateOf<HostProfile?>(null) }

    val isBusy = creationState.step == HostCreationStep.SEARCHING_WIKIDATA ||
        creationState.step == HostCreationStep.HARVESTING ||
        creationState.step == HostCreationStep.VERIFYING

    val filteredHosts = remember(hosts, libraryFilter) {
        val q = libraryFilter.trim().lowercase()
        if (q.isEmpty()) hosts else hosts.filter { h ->
            h.displayName.lowercase().contains(q) ||
                h.description.lowercase().contains(q) ||
                h.occupation.lowercase().contains(q) ||
                (h.wikidataQid?.lowercase()?.contains(q) == true)
        }
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // Card 1: Create Any Host
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = StudioSurface),
                border = BorderStroke(1.dp, StudioAmber.copy(alpha = 0.45f)),
                shape = RoundedCornerShape(16.dp)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Default.PersonAdd, contentDescription = null, tint = StudioAmber)
                            Spacer(Modifier.width(8.dp))
                            Text("Create Any Host", style = MaterialTheme.typography.titleMedium)
                        }
                        Surface(
                            color = StudioCyan.copy(alpha = 0.14f),
                            border = BorderStroke(1.dp, StudioCyan.copy(alpha = 0.4f)),
                            shape = RoundedCornerShape(20.dp)
                        ) {
                            Text(
                                "Synthetic AI Voice",
                                style = MaterialTheme.typography.labelSmall,
                                color = StudioCyan,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                            )
                        }
                    }

                    Spacer(Modifier.height(6.dp))
                    Text(
                        "Name any English-speaking host, podcaster, actor, or public figure. DebateCast resolves identity on Wikidata, harvests podcast RSS & public speech clips, and verifies the voiceprint across independent sources.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = StudioTextSecondary
                    )
                    Spacer(Modifier.height(12.dp))

                    OutlinedTextField(
                        value = newHostName,
                        onValueChange = { newHostName = it },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        enabled = !isBusy,
                        placeholder = { Text("e.g. Lex Fridman, Andrew Huberman, Conan O'Brien") },
                        leadingIcon = {
                            Icon(
                                Icons.Default.Search,
                                contentDescription = null,
                                tint = StudioTextSecondary,
                                modifier = Modifier.size(18.dp)
                            )
                        },
                        trailingIcon = {
                            if (newHostName.isNotEmpty() && !isBusy) {
                                IconButton(onClick = { newHostName = "" }) {
                                    Icon(Icons.Default.Close, contentDescription = "Clear", modifier = Modifier.size(18.dp))
                                }
                            }
                        },
                        shape = RoundedCornerShape(12.dp),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = StudioAmber,
                            unfocusedBorderColor = StudioBorder,
                            focusedContainerColor = StudioSurfaceElevated,
                            unfocusedContainerColor = StudioSurfaceElevated
                        )
                    )

                    Spacer(Modifier.height(10.dp))
                    Button(
                        onClick = {
                            vm.startCreateHostSearch(newHostName)
                        },
                        enabled = !isBusy && newHostName.trim().length >= 2,
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.buttonColors(containerColor = StudioAmber)
                    ) {
                        if (isBusy) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                                color = Color(0xFF0F172A)
                            )
                            Spacer(Modifier.width(8.dp))
                            Text("Working...", fontWeight = FontWeight.Bold)
                        } else {
                            Icon(Icons.Default.PersonAdd, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("Research & Verify Host Voice", fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        }

        // Active Progress Card
        if (isBusy) {
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = StudioSurfaceElevated),
                    border = BorderStroke(1.dp, StudioCyan.copy(alpha = 0.55f)),
                    shape = RoundedCornerShape(16.dp)
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                AnimatedWaveformBars(active = true, color = StudioCyan, barCount = 4, maxHeight = 18.dp)
                                Spacer(Modifier.width(10.dp))
                                Text(
                                    when (creationState.step) {
                                        HostCreationStep.SEARCHING_WIKIDATA -> "Resolving Wikidata Identity"
                                        HostCreationStep.HARVESTING -> "Harvesting RSS & Public Audio"
                                        else -> "Verifying Speaker Voiceprint"
                                    },
                                    style = MaterialTheme.typography.titleSmall,
                                    color = StudioCyan
                                )
                            }
                            TextButton(onClick = { vm.cancelHostCreation() }) {
                                Text("Cancel", color = StudioRose)
                            }
                        }
                        Spacer(Modifier.height(6.dp))
                        Text(
                            creationState.statusDetail,
                            style = MaterialTheme.typography.bodyMedium,
                            color = StudioTextSecondary
                        )
                        Spacer(Modifier.height(10.dp))
                        LinearProgressIndicator(
                            progress = { creationState.progressFraction.coerceIn(0.05f, 1f) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(6.dp)
                                .clip(RoundedCornerShape(3.dp)),
                            color = StudioCyan,
                            trackColor = StudioBorder
                        )
                    }
                }
            }
        }

        // Wikidata Disambiguation Card
        if (creationState.step == HostCreationStep.DISAMBIGUATING) {
            item {
                WikidataDisambiguationCard(
                    query = creationState.query,
                    candidates = creationState.wikidataCandidates,
                    onPick = { cand ->
                        newHostName = ""
                        vm.selectWikidataCandidate(cand, creationState.query)
                    },
                    onUsePlainName = {
                        newHostName = ""
                        vm.selectWikidataCandidate(null, creationState.query)
                    },
                    onCancel = { vm.cancelHostCreation() }
                )
            }
        }

        // One-Tap 5-Second Ear-Check Card (never silently clones ambiguous speaker)
        if (creationState.step == HostCreationStep.EAR_CHECK_REQUIRED && creationState.earCheckSession != null) {
            item {
                EarCheckCard(
                    session = creationState.earCheckSession!!,
                    playingEpisodeId = playback.episodeId,
                    isPlaying = playback.isPlaying,
                    onPreview = { vm.previewEarCheckCandidate(it) },
                    onConfirm = {
                        newHostName = ""
                        vm.confirmEarCheckCandidate(it)
                    },
                    onCancel = { vm.cancelHostCreation() }
                )
            }
        }

        // Error Card
        if (creationState.step == HostCreationStep.ERROR && creationState.errorMessage != null) {
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF261117)),
                    border = BorderStroke(1.dp, StudioRose.copy(alpha = 0.65f)),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Default.ErrorOutline, contentDescription = null, tint = StudioRose)
                        Spacer(Modifier.width(10.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Host Creation Failed", style = MaterialTheme.typography.titleSmall, color = StudioRose)
                            Text(creationState.errorMessage!!, style = MaterialTheme.typography.bodyMedium)
                        }
                        IconButton(onClick = { vm.cancelHostCreation() }) {
                            Icon(Icons.Default.Close, contentDescription = "Dismiss", tint = StudioTextSecondary)
                        }
                    }
                }
            }
        }

        // Host Library Header + Search
        item {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "Host Library (${hosts.size})",
                    style = MaterialTheme.typography.titleLarge
                )
                if (hosts.isNotEmpty()) {
                    OutlinedTextField(
                        value = libraryFilter,
                        onValueChange = { libraryFilter = it },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        placeholder = { Text("Filter saved hosts by name, role, or QID...") },
                        leadingIcon = {
                            Icon(
                                Icons.Default.Search,
                                contentDescription = null,
                                tint = StudioTextSecondary,
                                modifier = Modifier.size(18.dp)
                            )
                        },
                        trailingIcon = {
                            if (libraryFilter.isNotEmpty()) {
                                IconButton(onClick = { libraryFilter = "" }) {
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
                }
            }
        }

        if (filteredHosts.isEmpty()) {
            item {
                Surface(
                    color = StudioSurface,
                    border = BorderStroke(1.dp, StudioBorder),
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Icon(
                            Icons.Default.GraphicEq,
                            contentDescription = null,
                            tint = StudioTextSecondary,
                            modifier = Modifier.size(32.dp)
                        )
                        Spacer(Modifier.height(8.dp))
                        Text(
                            if (hosts.isEmpty()) "No saved hosts yet" else "No hosts match \"$libraryFilter\"",
                            style = MaterialTheme.typography.titleSmall
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "Create a host above once to verify and cache their voiceprint. Verified hosts are saved locally and immediately selectable in Studio.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = StudioTextSecondary
                        )
                    }
                }
            }
        } else {
            items(filteredHosts, key = { it.id }) { host ->
                HostLibraryCard(
                    host = host,
                    busy = isBusy,
                    onPlay = { vm.previewHostClip(host) },
                    onReverify = { vm.reverifyHost(host) },
                    onDelete = { deleteCandidate = host }
                )
            }
        }

        item { Spacer(Modifier.height(16.dp)) }
    }

    // Confirm Delete Host Dialog
    deleteCandidate?.let { host ->
        AlertDialog(
            onDismissRequest = { deleteCandidate = null },
            containerColor = StudioSurface,
            title = { Text("Delete ${host.displayName}?") },
            text = {
                Text(
                    "Removes ${host.displayName}'s cached voice clips, embedding, and profile from your Host Library. Saved episodes are not affected.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = StudioTextSecondary
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        vm.deleteHost(host.id)
                        deleteCandidate = null
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = StudioRose)
                ) {
                    Text("Delete", color = Color(0xFF1F0A0F), fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteCandidate = null }) { Text("Cancel") }
            }
        )
    }
}

@Composable
private fun WikidataDisambiguationCard(
    query: String,
    candidates: List<WikidataCandidate>,
    onPick: (WikidataCandidate) -> Unit,
    onUsePlainName: () -> Unit,
    onCancel: () -> Unit
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = StudioSurfaceElevated),
        border = BorderStroke(1.dp, StudioAmber.copy(alpha = 0.6f)),
        shape = RoundedCornerShape(16.dp)
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Select Matching Identity", style = MaterialTheme.typography.titleMedium, color = StudioAmber)
                IconButton(onClick = onCancel, modifier = Modifier.size(28.dp)) {
                    Icon(Icons.Default.Close, contentDescription = "Cancel", tint = StudioTextSecondary)
                }
            }
            Text(
                "Choose the Wikidata profile for \"$query\" so the host cache is keyed accurately:",
                style = MaterialTheme.typography.bodyMedium,
                color = StudioTextSecondary
            )

            candidates.forEach { cand ->
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = StudioSurface,
                    border = BorderStroke(1.dp, StudioBorder),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onPick(cand) }
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                cand.label,
                                style = MaterialTheme.typography.titleSmall,
                                modifier = Modifier.weight(1f, fill = false)
                            )
                            Surface(
                                color = StudioCyan.copy(alpha = 0.14f),
                                shape = RoundedCornerShape(6.dp)
                            ) {
                                Text(
                                    cand.qid,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = StudioCyan,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                )
                            }
                        }
                        if (cand.occupation.isNotBlank()) {
                            Spacer(Modifier.height(2.dp))
                            Text(
                                cand.occupation,
                                style = MaterialTheme.typography.labelMedium,
                                color = StudioAmber
                            )
                        }
                        if (cand.description.isNotBlank()) {
                            Spacer(Modifier.height(2.dp))
                            Text(
                                cand.description,
                                style = MaterialTheme.typography.labelMedium,
                                color = StudioTextSecondary,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }

            OutlinedButton(
                onClick = onUsePlainName,
                modifier = Modifier.fillMaxWidth(),
                border = BorderStroke(1.dp, StudioBorder)
            ) {
                Text("None of these — continue with \"$query\"")
            }
        }
    }
}

@Composable
private fun EarCheckCard(
    session: EarCheckSession,
    playingEpisodeId: String?,
    isPlaying: Boolean,
    onPreview: (EarCheckCandidate) -> Unit,
    onConfirm: (EarCheckCandidate) -> Unit,
    onCancel: () -> Unit
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = Color(0xFF151C29)),
        border = BorderStroke(1.5.dp, StudioAmber.copy(alpha = 0.75f)),
        shape = RoundedCornerShape(16.dp)
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Hearing, contentDescription = null, tint = StudioAmber)
                Spacer(Modifier.width(8.dp))
                Text(
                    "5-Second Ear-Check: ${session.displayName}",
                    style = MaterialTheme.typography.titleMedium,
                    color = StudioAmber,
                    modifier = Modifier.weight(1f)
                )
            }
            Text(
                session.reason,
                style = MaterialTheme.typography.bodyMedium,
                color = StudioTextSecondary
            )
            Text(
                "Tap ▶ to listen to each 5-second candidate, then confirm which clip is actually ${session.displayName}. DebateCast never silently clones an ambiguous speaker.",
                style = MaterialTheme.typography.labelMedium,
                color = StudioCyan
            )

            session.candidates.forEachIndexed { idx, cand ->
                val activePlay = isPlaying && playingEpisodeId?.contains(cand.candidateId) == true
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = StudioSurface,
                    border = BorderStroke(1.dp, if (activePlay) StudioCyan else StudioBorder),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            IconButton(
                                onClick = { onPreview(cand) },
                                modifier = Modifier
                                    .size(40.dp)
                                    .clip(CircleShape)
                                    .background(StudioCyan.copy(alpha = 0.16f))
                            ) {
                                Icon(
                                    Icons.Default.PlayArrow,
                                    contentDescription = "Play 5s clip ${idx + 1}",
                                    tint = StudioCyan
                                )
                            }
                            Spacer(Modifier.width(10.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    "Candidate #${idx + 1} • ${sourceKindLabel(cand.provenance.sourceKind)}",
                                    style = MaterialTheme.typography.titleSmall
                                )
                                Text(
                                    cand.provenance.sourceTitle,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = StudioTextSecondary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                val cosStr = if (cand.clusterAvgCosine > 0f) {
                                    " • cos ${String.format(Locale.US, "%.2f", cand.clusterAvgCosine)}"
                                } else ""
                                Text(
                                    "SNR ${String.format(Locale.US, "%.0f", cand.snrDb)} dB • ${cand.distinctSourceCount} source(s) • ${String.format(Locale.US, "%.1f", cand.durationSec)}s$cosStr",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = StudioTextSecondary
                                )
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                        Button(
                            onClick = { onConfirm(cand) },
                            modifier = Modifier.fillMaxWidth(),
                            colors = ButtonDefaults.buttonColors(containerColor = StudioEmerald)
                        ) {
                            Icon(Icons.Default.CheckCircle, contentDescription = null, tint = Color(0xFF062116), modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(
                                "This is ${session.displayName}",
                                color = Color(0xFF062116),
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }
            }

            OutlinedButton(
                onClick = onCancel,
                modifier = Modifier.fillMaxWidth(),
                border = BorderStroke(1.dp, StudioRose.copy(alpha = 0.6f))
            ) {
                Text("None of these — Cancel", color = StudioRose)
            }
        }
    }
}

@Composable
private fun HostLibraryCard(
    host: HostProfile,
    busy: Boolean,
    onPlay: () -> Unit,
    onReverify: () -> Unit,
    onDelete: () -> Unit
) {
    var showProvenance by remember { mutableStateOf(false) }
    val accent = Color(host.accentColorHex)

    val (badgeLabel, badgeColor) = when (host.verificationStatus) {
        HostVerificationStatus.VERIFIED_AUTO ->
            "Auto-Verified (${String.format(Locale.US, "%.2f", host.verificationConfidence)})" to StudioEmerald
        HostVerificationStatus.VERIFIED_CATALOG -> "Catalog Verified" to StudioEmerald
        HostVerificationStatus.VERIFIED_EAR_CHECK -> "Ear-Verified" to StudioCyan
        HostVerificationStatus.NEEDS_EAR_CHECK -> "Needs Ear-Check" to StudioAmber
        HostVerificationStatus.UNVERIFIED -> "Unverified" to StudioRose
    }

    Card(
        colors = CardDefaults.cardColors(containerColor = StudioSurface),
        border = BorderStroke(1.dp, StudioBorder),
        shape = RoundedCornerShape(14.dp)
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(accent.copy(alpha = 0.2f)),
                    contentAlignment = Alignment.Center
                ) {
                    val initials = host.displayName
                        .split(" ")
                        .mapNotNull { it.firstOrNull()?.uppercaseChar() }
                        .take(2)
                        .joinToString("")
                    Text(initials, fontWeight = FontWeight.Bold, color = accent)
                }
                Spacer(Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            host.displayName,
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        if (host.isVerified) {
                            Spacer(Modifier.width(4.dp))
                            Icon(
                                Icons.Default.Verified,
                                contentDescription = "Verified",
                                tint = badgeColor,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                        host.wikidataQid?.let { qid ->
                            Spacer(Modifier.width(6.dp))
                            Surface(
                                color = StudioSurfaceElevated,
                                shape = RoundedCornerShape(6.dp)
                            ) {
                                Text(
                                    qid,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = StudioTextSecondary,
                                    modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                                )
                            }
                        }
                    }
                    val subtitle = host.occupation.ifBlank { host.description }.ifBlank { "Custom verified host" }
                    Text(
                        subtitle,
                        style = MaterialTheme.typography.labelMedium,
                        color = StudioTextSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            Spacer(Modifier.height(8.dp))
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Surface(
                    color = badgeColor.copy(alpha = 0.15f),
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Text(
                        badgeLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = badgeColor,
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
                    )
                }
                Text(
                    "${host.referenceClips.size} clip(s)" +
                        (if (host.speakerEmbedding.isNotEmpty()) " • ${host.speakerEmbedding.size}d voiceprint" else "") +
                        (if (host.rssFeedUrls.isNotEmpty()) " • ${host.rssFeedUrls.size} RSS" else ""),
                    style = MaterialTheme.typography.labelSmall,
                    color = StudioTextSecondary
                )
            }

            host.styleProfile?.let { style ->
                Spacer(Modifier.height(6.dp))
                Text("Cached style • ${style.delivery}", color = StudioCyan, style = MaterialTheme.typography.labelMedium)
            }
            if (host.verificationNote.isNotBlank()) {
                Spacer(Modifier.height(4.dp))
                Text(
                    host.verificationNote,
                    style = MaterialTheme.typography.labelSmall,
                    color = StudioTextSecondary
                )
            }

            Spacer(Modifier.height(4.dp))
            Text(
                host.syntheticVoiceLabel,
                style = MaterialTheme.typography.labelSmall,
                color = StudioAmber.copy(alpha = 0.85f)
            )

            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    OutlinedButton(
                        onClick = onPlay,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                    ) {
                        Icon(Icons.Default.PlayArrow, contentDescription = null, tint = StudioCyan, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Play", color = StudioCyan, style = MaterialTheme.typography.labelMedium)
                    }
                    OutlinedButton(
                        onClick = onReverify,
                        enabled = !busy,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                    ) {
                        Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Re-verify", style = MaterialTheme.typography.labelMedium)
                    }
                }
                Row {
                    IconButton(onClick = { showProvenance = !showProvenance }) {
                        Icon(
                            if (showProvenance) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                            contentDescription = "Provenance",
                            tint = StudioTextSecondary
                        )
                    }
                    IconButton(onClick = onDelete, enabled = !busy) {
                        Icon(Icons.Default.Delete, contentDescription = "Delete host", tint = StudioRose)
                    }
                }
            }

            AnimatedVisibility(visible = showProvenance) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(StudioSurfaceElevated)
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text("Voice Provenance", style = MaterialTheme.typography.labelMedium, color = StudioCyan)
                    if (host.provenance.isEmpty()) {
                        Text("No source provenance recorded.", style = MaterialTheme.typography.labelSmall, color = StudioTextSecondary)
                    } else {
                        host.provenance.forEach { p ->
                            Text(
                                "• [${sourceKindLabel(p.sourceKind)}] ${p.sourceTitle}\n" +
                                    "  ${String.format(Locale.US, "%.1f–%.1fs", p.clipStartSec, p.clipEndSec)} • SNR ${String.format(Locale.US, "%.0f", p.snrDb)} dB\n" +
                                    "  ${p.sourceUrl}",
                                style = MaterialTheme.typography.labelSmall,
                                color = StudioTextSecondary
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun sourceKindLabel(kind: SampleSourceKind): String = when (kind) {
    SampleSourceKind.CATALOG_CACHE -> "Catalog"
    SampleSourceKind.PODCAST_RSS -> "Podcast RSS"
    SampleSourceKind.WIKIMEDIA -> "Wikimedia"
    SampleSourceKind.INTERNET_ARCHIVE -> "Archive.org"
    SampleSourceKind.LOCAL_FILE -> "Local"
}
