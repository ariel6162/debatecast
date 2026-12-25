package com.debatecast.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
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
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Verified
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.debatecast.app.engine.ScriptChecker
import com.debatecast.app.model.DialogueTurn
import com.debatecast.app.model.TurnType
import com.debatecast.app.model.Episode
import com.debatecast.app.model.EpisodeStatus
import com.debatecast.app.model.GroundingStatus
import com.debatecast.app.model.SourceFact
import com.debatecast.app.ui.theme.StudioAmber
import com.debatecast.app.ui.theme.StudioBorder
import com.debatecast.app.ui.theme.StudioCyan
import com.debatecast.app.ui.theme.StudioEmerald
import com.debatecast.app.ui.theme.StudioObsidian
import com.debatecast.app.ui.theme.StudioRose
import com.debatecast.app.ui.theme.StudioSurface
import com.debatecast.app.ui.theme.StudioSurfaceElevated
import com.debatecast.app.ui.theme.StudioTextSecondary

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ScriptReviewScreen(
    episode: Episode,
    vm: DebateViewModel,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val figures by vm.figures.collectAsState()
    val genProgress by vm.generationProgress.collectAsState()
    val uploadedLogUrl by vm.uploadedLogUrl.collectAsState()
    val isUploadingLogs by vm.isUploadingLogs.collectAsState()
    val hostScript = episode.hostScript
    val report = remember(episode) { if (hostScript != null) ScriptChecker.check(episode) else null }
    val sourcesById = remember(episode.sources) { episode.sources.associateBy { it.id } }
    val colorBySpeaker = remember(figures) { figures.associate { it.id to Color(it.accentColorHex) } }

    var inspectedSource by remember { mutableStateOf<SourceFact?>(null) }
    var editingTurn by remember { mutableStateOf<DialogueTurn?>(null) }
    var showAddTurnDialog by remember { mutableStateOf(false) }
    var showEditTitleDialog by remember { mutableStateOf(false) }
    var showRegenerateConfirm by remember { mutableStateOf(false) }

    BackHandler {
        if (!genProgress.active) {
            onBack()
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(StudioObsidian)
            .systemBarsPadding()
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            // Top Header
            Surface(color = StudioSurface, tonalElevation = 2.dp) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = { if (!genProgress.active) onBack() }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .clickable { showEditTitleDialog = true }
                    ) {
                        Text(
                            "Review Script Before Voicing",
                            style = MaterialTheme.typography.labelSmall,
                            color = StudioAmber
                        )
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                episode.title,
                                style = MaterialTheme.typography.titleMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false)
                            )
                            Spacer(Modifier.width(4.dp))
                            Icon(
                                Icons.Default.Edit,
                                contentDescription = "Edit title",
                                tint = StudioTextSecondary,
                                modifier = Modifier.size(14.dp)
                            )
                        }
                    }
                    TextButton(onClick = { showAddTurnDialog = true }) {
                        Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Line")
                    }
                }
            }

            LazyColumn(
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                // Grounding Coverage Card + Quick Actions (Copy / Regenerate)
                item {
                    val verifiedCount = episode.turns.count {
                        it.groundingStatus == GroundingStatus.VERIFIED ||
                            it.groundingStatus == GroundingStatus.HOST_TRANSITION
                    }
                    val ratio = verifiedCount.toFloat() / episode.turns.size.coerceAtLeast(1)
                    Card(
                        colors = CardDefaults.cardColors(containerColor = StudioSurface),
                        border = BorderStroke(1.dp, StudioBorder),
                        shape = RoundedCornerShape(16.dp)
                    ) {
                        Column(modifier = Modifier.padding(14.dp)) {
                            if (report != null && hostScript != null) {
                                Text(hostScript.syntheticLabel, color = StudioAmber, style = MaterialTheme.typography.titleSmall)
                                Text("${report.wordCount} spoken words • ${episode.sources.size} sources")
                                if (episode.status == EpisodeStatus.VOICED) {
                                    Text("Changing turns returns this episode to draft until you approve and voice it again.",
                                        style = MaterialTheme.typography.bodyMedium, color = StudioAmber)
                                }
                                Text(
                                    "Check claims against the excerpts. Only verbatim quotes are checked for exact wording.",
                                    color = StudioTextSecondary, style = MaterialTheme.typography.bodyMedium
                                )
                                if (hostScript.catchphrases.isNotEmpty()) {
                                    Text(
                                        "At most two uses combined • ${hostScript.catchphrases.joinToString(" / ")}",
                                        style = MaterialTheme.typography.labelMedium, color = StudioCyan
                                    )
                                }
                                report.issues.forEach { Text(it, color = StudioRose) }
                                if (report.turnIssues.isNotEmpty()) {
                                    Text("Resolve flagged turns below before approval.", color = StudioRose)
                                }
                            } else {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        "${episode.turns.size} lines • ${episode.sources.size} real sources",
                                        style = MaterialTheme.typography.titleSmall,
                                        color = StudioEmerald
                                    )
                                    Text(
                                        "$verifiedCount/${episode.turns.size} verified",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = if (ratio >= 0.8f) StudioEmerald else StudioAmber
                                    )
                                }
                                Spacer(Modifier.height(6.dp))
                                LinearProgressIndicator(
                                    progress = { ratio.coerceIn(0f, 1f) },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(5.dp)
                                        .clip(RoundedCornerShape(3.dp)),
                                    color = StudioEmerald,
                                    trackColor = StudioSurfaceElevated
                                )
                                Spacer(Modifier.height(8.dp))
                                Text(
                                    "Tap any [S#] pill to verify the original source excerpt, reorder/edit lines, or re-draft.",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = StudioTextSecondary
                                )
                            }
                            Spacer(Modifier.height(10.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(
                                    onClick = {
                                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                        cm.setPrimaryClip(
                                            ClipData.newPlainText(episode.title, vm.formatTranscriptForShare(episode))
                                        )
                                        vm.showMessage("Full script & sources copied.")
                                    },
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(15.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Copy Script", style = MaterialTheme.typography.labelMedium)
                                }
                                OutlinedButton(
                                    onClick = { showRegenerateConfirm = true },
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(15.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Re-draft", style = MaterialTheme.typography.labelMedium)
                                }
                            }
                            episode.researchWarnings.forEach { warn ->
                                Spacer(Modifier.height(8.dp))
                                Row(verticalAlignment = Alignment.Top) {
                                    Icon(
                                        Icons.Default.Warning,
                                        contentDescription = null,
                                        tint = StudioAmber,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Spacer(Modifier.width(6.dp))
                                    Text(warn, style = MaterialTheme.typography.labelMedium, color = StudioAmber)
                                }
                            }
                        }
                    }
                }

                // Dialogue turn cards with reorder + edit + delete + sources
                itemsIndexed(episode.turns, key = { _, t -> t.id }) { idx, turn ->
                    val spkColor = if (turn.speakerId == "host") {
                        StudioTextSecondary
                    } else {
                        colorBySpeaker[turn.speakerId] ?: StudioCyan
                    }
                    val statusColor = when (turn.groundingStatus) {
                        GroundingStatus.VERIFIED -> StudioEmerald
                        GroundingStatus.PARTIAL -> StudioAmber
                        GroundingStatus.UNVERIFIED -> StudioRose
                        GroundingStatus.HOST_TRANSITION -> StudioTextSecondary
                    }

                    Card(
                        colors = CardDefaults.cardColors(containerColor = StudioSurface),
                        border = BorderStroke(1.dp, StudioBorder),
                        shape = RoundedCornerShape(14.dp)
                    ) {
                        Column(modifier = Modifier.padding(14.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text(
                                        turn.speakerName,
                                        style = MaterialTheme.typography.titleMedium,
                                        color = spkColor,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f, fill = false)
                                    )
                                    if (report == null) {
                                        Spacer(Modifier.width(8.dp))
                                        Surface(
                                            color = statusColor.copy(alpha = 0.14f),
                                            shape = RoundedCornerShape(8.dp)
                                        ) {
                                            Row(
                                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Icon(
                                                    if (turn.groundingStatus == GroundingStatus.VERIFIED) {
                                                        Icons.Default.Verified
                                                    } else {
                                                        Icons.Default.Warning
                                                    },
                                                    contentDescription = null,
                                                    tint = statusColor,
                                                    modifier = Modifier.size(12.dp)
                                                )
                                                Spacer(Modifier.width(3.dp))
                                                Text(
                                                    when (turn.groundingStatus) {
                                                        GroundingStatus.VERIFIED -> "Sourced"
                                                        GroundingStatus.PARTIAL -> "Check"
                                                        GroundingStatus.UNVERIFIED -> "No Source"
                                                        GroundingStatus.HOST_TRANSITION -> "Host"
                                                    },
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = statusColor
                                                )
                                            }
                                        }
                                    }
                                }

                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    if (idx > 0) {
                                        IconButton(
                                            onClick = { vm.moveTurn(episode.id, turn.id, -1) },
                                            modifier = Modifier.size(28.dp)
                                        ) {
                                            Icon(Icons.Default.ArrowUpward, contentDescription = "Move up", tint = StudioTextSecondary, modifier = Modifier.size(16.dp))
                                        }
                                    }
                                    if (idx < episode.turns.lastIndex) {
                                        IconButton(
                                            onClick = { vm.moveTurn(episode.id, turn.id, +1) },
                                            modifier = Modifier.size(28.dp)
                                        ) {
                                            Icon(Icons.Default.ArrowDownward, contentDescription = "Move down", tint = StudioTextSecondary, modifier = Modifier.size(16.dp))
                                        }
                                    }
                                    IconButton(
                                        onClick = { editingTurn = turn },
                                        modifier = Modifier.size(30.dp)
                                    ) {
                                        Icon(Icons.Default.Edit, contentDescription = "Edit line", modifier = Modifier.size(17.dp))
                                    }
                                    if (episode.turns.size > 1) {
                                        IconButton(
                                            onClick = { vm.deleteTurn(episode.id, turn.id) },
                                            modifier = Modifier.size(30.dp)
                                        ) {
                                            Icon(
                                                Icons.Default.Delete,
                                                contentDescription = "Delete line",
                                                tint = StudioRose.copy(alpha = 0.8f),
                                                modifier = Modifier.size(17.dp)
                                            )
                                        }
                                    }
                                }
                            }

                            Spacer(Modifier.height(8.dp))
                            if (report != null) {
                                val errors = report.turnIssues[turn.id].orEmpty()
                                val label = if (turn.type == TurnType.VERBATIM_QUOTE && errors.isNotEmpty()) {
                                    "Proposed quote • check source"
                                } else turn.type.label
                                Text("${idx + 1} • $label", color = StudioCyan, style = MaterialTheme.typography.labelMedium)
                                errors.forEach { Text(it, color = StudioRose, style = MaterialTheme.typography.bodyMedium) }
                            }
                            Text(turn.text, style = MaterialTheme.typography.bodyLarge)
                            if (report != null) {
                                TextButton(
                                    onClick = { vm.draftHostEpisode(episode, turn.id) },
                                    enabled = !genProgress.active
                                ) {
                                    Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Text("Regenerate turn")
                                }
                            }

                            if (turn.sourceIds.isNotEmpty()) {
                                Spacer(Modifier.height(10.dp))
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    turn.sourceIds.forEach { sid ->
                                        val src = sourcesById[sid]
                                        Surface(
                                            color = StudioSurfaceElevated,
                                            border = BorderStroke(1.dp, StudioCyan.copy(alpha = 0.4f)),
                                            shape = RoundedCornerShape(10.dp),
                                            modifier = Modifier.clickable {
                                                if (src != null) inspectedSource = src
                                            }
                                        ) {
                                            Text(
                                                "[$sid] ${src?.sourceType ?: "Source"}",
                                                style = MaterialTheme.typography.labelMedium,
                                                color = StudioCyan,
                                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                item { Spacer(Modifier.height(12.dp)) }
            }

            // Bottom Action Bar: Error Banner (if any) + Voice Episode Now
            Surface(color = StudioSurface, tonalElevation = 4.dp) {
                Column(modifier = Modifier.padding(16.dp)) {
                    genProgress.error?.let { errText ->
                        Card(
                            colors = CardDefaults.cardColors(containerColor = Color(0xFF261117)),
                            border = BorderStroke(1.dp, StudioRose.copy(alpha = 0.7f)),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(modifier = Modifier.padding(12.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(Icons.Default.ErrorOutline, contentDescription = null, tint = StudioRose, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text(
                                        "Generation Error",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = StudioRose,
                                        fontWeight = FontWeight.Bold,
                                        modifier = Modifier.weight(1f)
                                    )
                                    TextButton(onClick = { vm.dismissGenerationError() }) {
                                        Text("Dismiss", color = StudioTextSecondary)
                                    }
                                }
                                Text(errText, style = MaterialTheme.typography.bodyMedium)
                                Spacer(Modifier.height(8.dp))
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    OutlinedButton(
                                        onClick = {
                                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                            cm.setPrimaryClip(ClipData.newPlainText("DebateCast Logs", vm.buildFullLogReport()))
                                            vm.showMessage("Diagnostic logs copied.")
                                        },
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(15.dp))
                                        Spacer(Modifier.width(4.dp))
                                        Text("Copy Logs")
                                    }
                                    Button(
                                        onClick = {
                                            vm.uploadDiagnosticLogs { url ->
                                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                                cm.setPrimaryClip(ClipData.newPlainText("DebateCast Log URL", url))
                                            }
                                        },
                                        enabled = !isUploadingLogs,
                                        colors = ButtonDefaults.buttonColors(containerColor = StudioCyan),
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Icon(Icons.Default.Share, contentDescription = null, tint = Color(0xFF082F49), modifier = Modifier.size(15.dp))
                                        Spacer(Modifier.width(4.dp))
                                        Text(
                                            if (isUploadingLogs) "Uploading..." else "Get Log Link",
                                            color = Color(0xFF082F49),
                                            fontWeight = FontWeight.Bold
                                        )
                                    }
                                }
                                uploadedLogUrl?.let { url ->
                                    Spacer(Modifier.height(6.dp))
                                    Text("Log link copied: $url", style = MaterialTheme.typography.labelMedium, color = StudioCyan)
                                }
                            }
                        }
                        Spacer(Modifier.height(10.dp))
                    }

                    Button(
                        onClick = { vm.approveAndVoice(episode) },
                        enabled = !genProgress.active && report?.canApprove != false,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(52.dp),
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = StudioAmber)
                    ) {
                        Icon(Icons.Default.GraphicEq, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text(
                            if (report != null && !report.canApprove) {
                                "Resolve script issues • ${report.wordCount} words"
                            } else if (report != null) {
                                "Approve & voice with AI"
                            } else if (episode.status == EpisodeStatus.VOICED) {
                                "Re-Voice Episode with ZipVoice"
                            } else {
                                "Approve Script & Voice Episode"
                            },
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        }

        if (genProgress.active) {
            GenerationProgressOverlay(
                stage = genProgress.stage,
                detail = genProgress.detail,
                fraction = genProgress.fraction,
                streamedPreview = genProgress.streamedPreview,
                startedAtMs = genProgress.startedAtMs,
                canCancel = genProgress.canCancel,
                onCancel = { vm.cancelActiveGeneration() }
            )
        }
    }

    // Source Inspection Bottom Sheet
    inspectedSource?.let { src ->
        ModalBottomSheet(
            onDismissRequest = { inspectedSource = null },
            containerColor = StudioSurface
        ) {
            Column(modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp)) {
                Text(
                    "[${src.id}] ${src.sourceType} • ${src.speakerName}",
                    style = MaterialTheme.typography.labelMedium,
                    color = StudioCyan
                )
                Spacer(Modifier.height(4.dp))
                Text(src.title, style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(10.dp))
                Surface(
                    color = StudioSurfaceElevated,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        src.excerpt,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(14.dp)
                    )
                }
                Spacer(Modifier.height(14.dp))
                OutlinedButton(
                    onClick = {
                        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(src.url))
                        context.startActivity(intent)
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(Icons.AutoMirrored.Filled.OpenInNew, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Open Original Source Page")
                }
                Spacer(Modifier.height(24.dp))
            }
        }
    }

    // Edit Episode Title Dialog
    if (showEditTitleDialog) {
        var titleDraft by remember(episode.title) { mutableStateOf(episode.title) }
        AlertDialog(
            onDismissRequest = { showEditTitleDialog = false },
            containerColor = StudioSurface,
            title = { Text("Rename Episode") },
            text = {
                OutlinedTextField(
                    value = titleDraft,
                    onValueChange = { titleDraft = it },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        vm.updateEpisodeTitle(episode.id, titleDraft)
                        showEditTitleDialog = false
                    },
                    enabled = titleDraft.trim().isNotEmpty()
                ) { Text("Save") }
            },
            dismissButton = {
                TextButton(onClick = { showEditTitleDialog = false }) { Text("Cancel") }
            }
        )
    }

    // Regenerate Script Confirmation Dialog
    if (showRegenerateConfirm) {
        AlertDialog(
            onDismissRequest = { showRegenerateConfirm = false },
            containerColor = StudioSurface,
            title = { Text("Re-draft Script?") },
            text = {
                Text(
                    "This will re-research real sources and generate a fresh script for \"${episode.topic}\", replacing the current turns.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = StudioTextSecondary
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showRegenerateConfirm = false
                        vm.regenerateScript(episode)
                    }
                ) { Text("Re-draft") }
            },
            dismissButton = {
                TextButton(onClick = { showRegenerateConfirm = false }) { Text("Cancel") }
            }
        )
    }

    if (hostScript != null) {
        if (editingTurn != null || showAddTurnDialog) {
            HostTurnEditor(episode, editingTurn, vm) {
                editingTurn = null
                showAddTurnDialog = false
            }
        }
        return
    }

    // Inline Edit Turn Dialog
    editingTurn?.let { turn ->
        var draft by remember(turn.id) { mutableStateOf(turn.text) }
        AlertDialog(
            onDismissRequest = { editingTurn = null },
            containerColor = StudioSurface,
            title = { Text("Edit ${turn.speakerName}'s Line") },
            text = {
                OutlinedTextField(
                    value = draft,
                    onValueChange = { draft = it },
                    minLines = 3,
                    maxLines = 8,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(onClick = {
                    vm.updateTurnText(episode.id, turn.id, draft)
                    editingTurn = null
                }) {
                    Text("Save")
                }
            },
            dismissButton = {
                TextButton(onClick = { editingTurn = null }) { Text("Cancel") }
            }
        )
    }

    // Add Custom Line Dialog
    if (showAddTurnDialog) {
        val options = remember(episode) {
            buildList {
                if (episode.includeHost) add("host" to "Host")
                episode.speakerIds.zip(episode.speakerNames).forEach { add(it) }
            }
        }
        var chosenIdx by remember { mutableStateOf(0) }
        var lineText by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showAddTurnDialog = false },
            containerColor = StudioSurface,
            title = { Text("Add Line to Script") },
            text = {
                Column {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        options.forEachIndexed { idx, (_, name) ->
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = if (idx == chosenIdx) StudioAmber.copy(alpha = 0.2f) else StudioSurfaceElevated,
                                border = BorderStroke(1.dp, if (idx == chosenIdx) StudioAmber else StudioBorder),
                                modifier = Modifier.clickable { chosenIdx = idx }
                            ) {
                                Text(
                                    name,
                                    style = MaterialTheme.typography.labelMedium,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                                )
                            }
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    OutlinedTextField(
                        value = lineText,
                        onValueChange = { lineText = it },
                        placeholder = { Text("Spoken English line...") },
                        minLines = 3,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val (sid, sname) = options[chosenIdx]
                        vm.addTurn(episode.id, sid, sname, lineText)
                        showAddTurnDialog = false
                    },
                    enabled = lineText.isNotBlank()
                ) {
                    Text("Add")
                }
            },
            dismissButton = {
                TextButton(onClick = { showAddTurnDialog = false }) { Text("Cancel") }
            }
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun HostTurnEditor(
    episode: Episode,
    turn: DialogueTurn?,
    vm: DebateViewModel,
    onDismiss: () -> Unit
) {
    var type by remember { mutableStateOf(turn?.type ?: TurnType.DIALOGUE) }
    var draft by remember { mutableStateOf(turn?.text.orEmpty()) }
    var citations by remember { mutableStateOf(turn?.sourceIds.orEmpty().filter { id -> episode.sources.any { it.id == id } }) }
    var speaker by remember {
        mutableStateOf(turn?.speakerId?.takeIf { it in episode.speakerIds }
            ?: episode.speakerIds.first { it != episode.spokenTurns.lastOrNull()?.speakerId })
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = StudioSurface,
        title = { Text(if (turn == null) "Add turn" else "Edit turn") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    TurnType.entries.forEach { option ->
                        FilterChip(selected = type == option, onClick = { type = option }, label = { Text(option.label) })
                    }
                }
                if (type != TurnType.DIRECTION) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        episode.speakerIds.zip(episode.speakerNames).forEach { (id, name) ->
                            FilterChip(selected = speaker == id, onClick = { speaker = id }, label = { Text(name) })
                        }
                    }
                }
                OutlinedTextField(
                    value = draft, onValueChange = { draft = it },
                    modifier = Modifier.fillMaxWidth(), minLines = 3, maxLines = 8
                )
                if (type != TurnType.DIRECTION) {
                    Spacer(Modifier.height(12.dp))
                    Text("Select sources", color = StudioAmber)
                    episode.sources.forEach { source ->
                        val selected = source.id in citations
                        FilterChip(
                            selected = selected,
                            onClick = { citations = if (selected) citations - source.id else citations + source.id },
                            label = { Text("[${source.id}] ${source.title}") }
                        )
                        if (selected) {
                            SelectionContainer {
                                Text(source.excerpt, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                enabled = draft.isNotBlank(),
                onClick = {
                    vm.saveHostTurn(episode.id, turn?.id, type, speaker, draft, citations)
                    onDismiss()
                }
            ) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}
