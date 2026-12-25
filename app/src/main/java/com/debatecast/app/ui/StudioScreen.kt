package com.debatecast.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.animation.AnimatedVisibility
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Verified
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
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
import com.debatecast.app.model.EpisodeLength
import com.debatecast.app.model.HostScript
import com.debatecast.app.model.VoiceFigure
import com.debatecast.app.ui.theme.AnimatedWaveformBars
import com.debatecast.app.ui.theme.StudioAmber
import com.debatecast.app.ui.theme.StudioBorder
import com.debatecast.app.ui.theme.StudioCyan
import com.debatecast.app.ui.theme.StudioEmerald
import com.debatecast.app.ui.theme.StudioRose
import com.debatecast.app.ui.theme.StudioSurface
import com.debatecast.app.ui.theme.StudioSurfaceElevated
import com.debatecast.app.ui.theme.StudioTextSecondary
import kotlinx.coroutines.delay

private val SUGGESTED_TOPICS = listOf(
    "Will AI replace human creativity or supercharge it?",
    "How social media shapes democracy and public trust",
    "What makes a great leader in a divided world?",
    "Philanthropy vs. government policy: what actually fixes big problems?",
    "The future of media, attention, and truth"
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun StudioScreen(
    vm: DebateViewModel,
    onCreateHost: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val modelStatus by vm.modelStatus.collectAsState()
    val figures by vm.figures.collectAsState()
    val selectedIds by vm.selectedSpeakerIds.collectAsState()
    val topic by vm.topic.collectAsState()
    val hostMode by vm.hostMode.collectAsState()
    val hosts by vm.hosts.collectAsState()
    val episodeHostIds by vm.episodeHostIds.collectAsState()
    val length by vm.episodeLength.collectAsState()
    val includeHost by vm.includeHost.collectAsState()
    val genProgress by vm.generationProgress.collectAsState()
    val voiceSearchState by vm.voiceSearchState.collectAsState()
    val uploadedLogUrl by vm.uploadedLogUrl.collectAsState()
    val isUploadingLogs by vm.isUploadingLogs.collectAsState()

    var showAddPersonDialog by remember { mutableStateOf(false) }
    var selectedCategory by remember { mutableStateOf("All") }
    var speakerSearchQuery by remember { mutableStateOf("") }

    val categories = remember(figures) {
        listOf("All") + figures.map { it.category }.distinct()
    }
    val selectedFigures = remember(figures, selectedIds) {
        selectedIds.mapNotNull { id -> figures.firstOrNull { it.id == id } }
    }
    val filteredFigures = remember(figures, selectedCategory, speakerSearchQuery) {
        val q = speakerSearchQuery.trim().lowercase()
        figures.filter { fig ->
            val catOk = selectedCategory == "All" || fig.category == selectedCategory
            val qOk = q.isEmpty() ||
                fig.displayName.lowercase().contains(q) ||
                fig.bioHint.lowercase().contains(q) ||
                fig.category.lowercase().contains(q)
            catOk && qOk
        }
    }

    Box(modifier = modifier.fillMaxSize()) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp)
        ) {
            // Persistent Error Card with 1-tap Copy Logs & Upload Log Link
            genProgress.error?.let { errText ->
                item {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = Color(0xFF261117)),
                        border = BorderStroke(1.dp, StudioRose.copy(alpha = 0.7f)),
                        shape = RoundedCornerShape(16.dp)
                    ) {
                        Column(modifier = Modifier.padding(14.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Default.ErrorOutline, contentDescription = null, tint = StudioRose)
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    "Generation Error",
                                    style = MaterialTheme.typography.titleMedium,
                                    color = StudioRose,
                                    modifier = Modifier.weight(1f)
                                )
                                TextButton(onClick = { vm.dismissGenerationError() }) {
                                    Text("Dismiss", color = StudioTextSecondary)
                                }
                            }
                            Spacer(Modifier.height(4.dp))
                            Text(errText, style = MaterialTheme.typography.bodyMedium)
                            Spacer(Modifier.height(10.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(
                                    onClick = {
                                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                        cm.setPrimaryClip(ClipData.newPlainText("DebateCast Logs", vm.buildFullLogReport()))
                                        vm.showMessage("Diagnostic logs copied.")
                                    },
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(6.dp))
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
                                    Icon(Icons.Default.Share, contentDescription = null, tint = Color(0xFF082F49), modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text(if (isUploadingLogs) "Uploading..." else "Get Log Link", color = Color(0xFF082F49), fontWeight = FontWeight.Bold)
                                }
                            }
                            uploadedLogUrl?.let { url ->
                                Spacer(Modifier.height(8.dp))
                                Text(
                                    "Log link copied: $url",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = StudioCyan
                                )
                            }
                        }
                    }
                }
            }

            // One-tap On-Device Model Setup / Upgrade Card
            if (!modelStatus.allModelsReady) {
                item {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = Color(0xFF1C170E)),
                        border = BorderStroke(1.dp, StudioAmber.copy(alpha = 0.55f)),
                        shape = RoundedCornerShape(18.dp)
                    ) {
                        Column(modifier = Modifier.padding(16.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Default.CloudDownload, contentDescription = null, tint = StudioAmber)
                                Spacer(Modifier.width(10.dp))
                                Text(
                                    if (modelStatus.llmReady && !modelStatus.ttsReady) {
                                        "Voice Engine Upgrade Ready"
                                    } else {
                                        "One-Time On-Device AI Setup"
                                    },
                                    style = MaterialTheme.typography.titleMedium,
                                    color = StudioAmber
                                )
                            }
                            Spacer(Modifier.height(6.dp))
                            Text(
                                if (modelStatus.llmReady && !modelStatus.ttsReady) {
                                    "Downloads the upgraded ZipVoice High-Fidelity Voice Engine (162 MB) for realistic speaker cloning. Your Gemma 4 model is already installed."
                                } else {
                                    "Downloads Gemma 4 (${modelStatus.llmTier.sizeLabel}) + ZipVoice High-Fidelity Voice Cloning (162 MB) directly to your Galaxy S25. 100% free, unlimited, no quotas."
                                },
                                style = MaterialTheme.typography.bodyMedium,
                                color = StudioTextSecondary
                            )
                            Spacer(Modifier.height(12.dp))
                            if (modelStatus.isDownloading) {
                                Text(
                                    modelStatus.activeDownloadLabel,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = StudioAmber
                                )
                                Spacer(Modifier.height(6.dp))
                                LinearProgressIndicator(
                                    progress = { modelStatus.activeDownloadProgress.coerceIn(0f, 1f) },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(8.dp)
                                        .clip(RoundedCornerShape(4.dp)),
                                    color = StudioAmber,
                                    trackColor = StudioSurfaceElevated
                                )
                            } else {
                                Button(
                                    onClick = { vm.downloadLocalModels() },
                                    modifier = Modifier.fillMaxWidth(),
                                    colors = ButtonDefaults.buttonColors(containerColor = StudioAmber)
                                ) {
                                    Icon(Icons.Default.CloudDownload, contentDescription = null)
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        if (modelStatus.llmReady && !modelStatus.ttsReady) {
                                            "Download Upgraded Voice Engine (162 MB)"
                                        } else {
                                            "Download Free On-Device Models"
                                        },
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                            }
                            modelStatus.errorMessage?.let { err ->
                                Spacer(Modifier.height(8.dp))
                                Text(err, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelMedium)
                            }
                        }
                    }
                }
            }

            item {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    FilterChip(selected = hostMode, onClick = { vm.setHostMode(true) }, label = { Text("Host episode") })
                    FilterChip(selected = !hostMode, onClick = { vm.setHostMode(false) }, label = { Text("Debate") })
                }
            }
            if (hostMode) {
                item {
                    val verified = hosts.filter { it.isVerified && it.referenceClips.isNotEmpty() }
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("Choose two hosts", style = MaterialTheme.typography.titleLarge)
                        Text(HostScript.LABEL, color = StudioAmber, style = MaterialTheme.typography.labelMedium)
                        Text(
                            "About 5 minutes in English • 750 words. Review and approve the script before voicing.",
                            color = StudioTextSecondary, style = MaterialTheme.typography.bodyMedium
                        )
                        if (verified.size < 2) {
                            Text("Add and verify two hosts in your library to start.", color = StudioCyan)
                        }
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            verified.forEach { host ->
                                val position = episodeHostIds.indexOf(host.id)
                                FilterChip(
                                    selected = position >= 0,
                                    enabled = position >= 0 || episodeHostIds.size < 2,
                                    onClick = { vm.toggleEpisodeHost(host.id) },
                                    label = {
                                        Text(if (position >= 0) "${position + 1}. ${host.displayName}" else host.displayName)
                                    }
                                )
                            }
                        }
                        OutlinedButton(onClick = onCreateHost) {
                            Icon(Icons.Default.Add, contentDescription = null)
                            Text("Create or manage hosts")
                        }
                        OutlinedTextField(
                            value = topic, onValueChange = { vm.setTopic(it) },
                            label = { Text("Episode topic") },
                            placeholder = { Text("What should the hosts explore?") },
                            modifier = Modifier.fillMaxWidth(), minLines = 2, maxLines = 4
                        )
                        Button(
                            onClick = { vm.draftHostEpisode() },
                            enabled = modelStatus.llmReady && !modelStatus.isDownloading && !genProgress.active &&
                                verified.count { it.id in episodeHostIds } == 2 && topic.isNotBlank(),
                            modifier = Modifier.fillMaxWidth(),
                            colors = ButtonDefaults.buttonColors(containerColor = StudioAmber)
                        ) { Text("Draft script for review") }
                    }
                }
                return@LazyColumn
            }

            // Section 1: Debaters & Selected Cast Roster
            item {
                Column {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column {
                            Text("1. Choose Debaters", style = MaterialTheme.typography.titleLarge)
                            Text(
                                "${selectedIds.size} of 2–4 speakers selected • Tap ▶ to audition",
                                style = MaterialTheme.typography.labelMedium,
                                color = StudioTextSecondary
                            )
                        }
                        OutlinedButton(
                            onClick = { showAddPersonDialog = true },
                            border = BorderStroke(1.dp, StudioCyan.copy(alpha = 0.6f)),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                        ) {
                            Icon(Icons.Default.Add, contentDescription = null, tint = StudioCyan, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Find Voice", color = StudioCyan, style = MaterialTheme.typography.labelMedium)
                        }
                    }

                    // Active Cast Roster Strip
                    AnimatedVisibility(visible = selectedFigures.isNotEmpty()) {
                        Column {
                            Spacer(Modifier.height(10.dp))
                            Surface(
                                color = StudioSurface,
                                border = BorderStroke(1.dp, StudioBorder),
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                FlowRow(
                                    modifier = Modifier.padding(10.dp),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    selectedFigures.forEach { fig ->
                                        val accent = Color(fig.accentColorHex)
                                        Surface(
                                            shape = RoundedCornerShape(20.dp),
                                            color = accent.copy(alpha = 0.16f),
                                            border = BorderStroke(1.dp, accent.copy(alpha = 0.7f)),
                                            modifier = Modifier.clickable { vm.toggleSpeaker(fig.id) }
                                        ) {
                                            Row(
                                                modifier = Modifier.padding(start = 10.dp, end = 6.dp, top = 5.dp, bottom = 5.dp),
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Box(
                                                    modifier = Modifier
                                                        .size(8.dp)
                                                        .clip(CircleShape)
                                                        .background(accent)
                                                )
                                                Spacer(Modifier.width(6.dp))
                                                Text(
                                                    fig.displayName,
                                                    style = MaterialTheme.typography.labelMedium,
                                                    fontWeight = FontWeight.SemiBold
                                                )
                                                Spacer(Modifier.width(4.dp))
                                                Icon(
                                                    Icons.Default.Close,
                                                    contentDescription = "Remove",
                                                    tint = StudioTextSecondary,
                                                    modifier = Modifier.size(14.dp)
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    Spacer(Modifier.height(10.dp))

                    // Instant speaker search bar
                    OutlinedTextField(
                        value = speakerSearchQuery,
                        onValueChange = { speakerSearchQuery = it },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        placeholder = { Text("Filter voices by name or role...") },
                        leadingIcon = { Icon(Icons.Default.Search, contentDescription = null, tint = StudioTextSecondary, modifier = Modifier.size(18.dp)) },
                        trailingIcon = {
                            if (speakerSearchQuery.isNotEmpty()) {
                                IconButton(onClick = { speakerSearchQuery = "" }) {
                                    Icon(Icons.Default.Close, contentDescription = "Clear search", modifier = Modifier.size(18.dp))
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

                    Spacer(Modifier.height(8.dp))

                    // Category filter pills
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        categories.forEach { cat ->
                            FilterChip(
                                selected = selectedCategory == cat,
                                onClick = { selectedCategory = cat },
                                label = { Text(cat) },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = StudioAmber.copy(alpha = 0.16f),
                                    selectedLabelColor = StudioAmber
                                )
                            )
                        }
                    }

                    Spacer(Modifier.height(10.dp))

                    if (filteredFigures.isEmpty()) {
                        Surface(
                            color = StudioSurface,
                            border = BorderStroke(1.dp, StudioBorder),
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier.padding(16.dp),
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                Text("No catalog voice matches \"$speakerSearchQuery\"", style = MaterialTheme.typography.bodyMedium)
                                Spacer(Modifier.height(8.dp))
                                OutlinedButton(onClick = { showAddPersonDialog = true }) {
                                    Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Search Online for Any Voice")
                                }
                            }
                        }
                    } else {
                        val rows = filteredFigures.chunked(2)
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            rows.forEach { pair ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    pair.forEach { fig ->
                                        SpeakerSelectCard(
                                            figure = fig,
                                            selected = fig.id in selectedIds,
                                            onClick = { vm.toggleSpeaker(fig.id) },
                                            onPreview = { vm.previewVoiceSample(fig) },
                                            modifier = Modifier.weight(1f)
                                        )
                                    }
                                    if (pair.size == 1) {
                                        Spacer(Modifier.weight(1f))
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Section 2: Topic
            item {
                Column {
                    Text("2. Debate Topic", style = MaterialTheme.typography.titleLarge)
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = topic,
                        onValueChange = { vm.setTopic(it) },
                        modifier = Modifier.fillMaxWidth(),
                        placeholder = { Text("e.g. Should social media algorithms be regulated?") },
                        minLines = 2,
                        maxLines = 4,
                        trailingIcon = {
                            if (topic.isNotEmpty()) {
                                IconButton(onClick = { vm.setTopic("") }) {
                                    Icon(Icons.Default.Close, contentDescription = "Clear topic", modifier = Modifier.size(18.dp))
                                }
                            }
                        },
                        shape = RoundedCornerShape(14.dp),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = StudioAmber,
                            unfocusedBorderColor = StudioBorder,
                            focusedContainerColor = StudioSurface,
                            unfocusedContainerColor = StudioSurface
                        )
                    )
                    Spacer(Modifier.height(8.dp))
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        SUGGESTED_TOPICS.forEach { idea ->
                            Surface(
                                shape = RoundedCornerShape(20.dp),
                                color = StudioSurfaceElevated,
                                border = BorderStroke(1.dp, StudioBorder),
                                modifier = Modifier.clickable { vm.setTopic(idea) }
                            ) {
                                Text(
                                    idea,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = StudioTextSecondary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                                )
                            }
                        }
                    }
                }
            }

            // Section 3: Episode Format
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = StudioSurface),
                    border = BorderStroke(1.dp, StudioBorder),
                    shape = RoundedCornerShape(16.dp)
                ) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Text("3. Episode Format", style = MaterialTheme.typography.titleMedium)
                        Spacer(Modifier.height(10.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            EpisodeLength.entries.forEach { opt ->
                                val isSel = opt == length
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = if (isSel) StudioAmber.copy(alpha = 0.16f) else StudioSurfaceElevated,
                                    border = BorderStroke(1.dp, if (isSel) StudioAmber else StudioBorder),
                                    modifier = Modifier
                                        .weight(1f)
                                        .clickable { vm.setEpisodeLength(opt) }
                                ) {
                                    Column(
                                        modifier = Modifier.padding(vertical = 10.dp),
                                        horizontalAlignment = Alignment.CenterHorizontally
                                    ) {
                                        Text(
                                            opt.label,
                                            fontWeight = FontWeight.SemiBold,
                                            color = if (isSel) StudioAmber else MaterialTheme.colorScheme.onSurface
                                        )
                                        Text(
                                            opt.approxMinutes,
                                            style = MaterialTheme.typography.labelMedium,
                                            color = StudioTextSecondary
                                        )
                                    }
                                }
                            }
                        }
                        Spacer(Modifier.height(12.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Include Neutral Podcast Host", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                                Text(
                                    "Brief intro & transitions between speakers",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = StudioTextSecondary
                                )
                            }
                            Switch(checked = includeHost, onCheckedChange = { vm.setIncludeHost(it) })
                        }
                    }
                }
            }

            // Primary CTA: Generate Grounded Script (user reads before voicing!)
            item {
                val canDraft = modelStatus.allModelsReady && selectedIds.size >= 2 && topic.trim().length >= 3 && !genProgress.active
                Button(
                    onClick = { vm.generateScript() },
                    enabled = canDraft,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(54.dp),
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = StudioAmber)
                ) {
                    Icon(Icons.Default.AutoAwesome, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text("Draft Grounded Script (Review First)", fontWeight = FontWeight.Bold)
                }
                if (!canDraft && !genProgress.active) {
                    Spacer(Modifier.height(6.dp))
                    val hint = when {
                        !modelStatus.allModelsReady -> "Finish the 1-tap on-device AI setup above to unlock drafting."
                        selectedIds.size < 2 -> "Select at least 2 speakers above."
                        else -> "Enter a debate topic above."
                    }
                    Text(
                        hint,
                        style = MaterialTheme.typography.labelMedium,
                        color = StudioTextSecondary
                    )
                }
                Spacer(Modifier.height(24.dp))
            }
        }

        // Live progress overlay with animated waveform, elapsed timer, and Cancel button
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

    // "+ Find Voice" Dialog
    if (showAddPersonDialog) {
        var nameInput by remember { mutableStateOf(speakerSearchQuery) }
        AlertDialog(
            onDismissRequest = { if (voiceSearchState == null) showAddPersonDialog = false },
            containerColor = StudioSurface,
            title = { Text("Find Any Public Figure's Voice") },
            text = {
                Column {
                    Text(
                        "Type any public figure's name in English. DebateCast searches Wikimedia Commons, Internet Archive, and public podcasts to extract a clean voice clip.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = StudioTextSecondary
                    )
                    Spacer(Modifier.height(12.dp))
                    OutlinedTextField(
                        value = nameInput,
                        onValueChange = { nameInput = it },
                        singleLine = true,
                        enabled = voiceSearchState == null,
                        placeholder = { Text("e.g. Albert Einstein, Neil deGrasse Tyson") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    voiceSearchState?.let { status ->
                        Spacer(Modifier.height(12.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp, color = StudioCyan)
                            Spacer(Modifier.width(10.dp))
                            Text(status, style = MaterialTheme.typography.labelMedium, color = StudioCyan)
                        }
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = { vm.searchAndAddOnlineVoice(nameInput) },
                    enabled = voiceSearchState == null && nameInput.trim().length >= 2
                ) {
                    Text("Search & Add")
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { showAddPersonDialog = false },
                    enabled = voiceSearchState == null
                ) {
                    Text("Close")
                }
            }
        )
    }
}

@Composable
private fun SpeakerSelectCard(
    figure: VoiceFigure,
    selected: Boolean,
    onClick: () -> Unit,
    onPreview: () -> Unit,
    modifier: Modifier = Modifier
) {
    val accent = Color(figure.accentColorHex)
    val bgBrush = if (selected) {
        Brush.linearGradient(listOf(accent.copy(alpha = 0.22f), StudioSurface))
    } else {
        Brush.linearGradient(listOf(StudioSurface, StudioSurface))
    }
    Surface(
        modifier = modifier.clickable(onClick = onClick),
        shape = RoundedCornerShape(14.dp),
        color = Color.Transparent,
        border = BorderStroke(
            width = if (selected) 1.5.dp else 1.dp,
            color = if (selected) accent else StudioBorder
        )
    ) {
        Row(
            modifier = Modifier
                .background(bgBrush)
                .padding(start = 10.dp, end = 4.dp, top = 10.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(CircleShape)
                    .background(accent.copy(alpha = if (selected) 0.30f else 0.18f)),
                contentAlignment = Alignment.Center
            ) {
                if (selected) {
                    Icon(Icons.Default.Check, contentDescription = null, tint = accent, modifier = Modifier.size(18.dp))
                } else {
                    val initials = figure.displayName
                        .split(" ")
                        .mapNotNull { it.firstOrNull()?.uppercaseChar() }
                        .take(2)
                        .joinToString("")
                    Text(
                        initials,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold,
                        color = accent
                    )
                }
            }
            Spacer(Modifier.width(8.dp))
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        figure.displayName,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    if (figure.verified) {
                        Spacer(Modifier.width(3.dp))
                        Icon(
                            Icons.Default.Verified,
                            contentDescription = "Verified Voice",
                            tint = StudioEmerald,
                            modifier = Modifier.size(13.dp)
                        )
                    }
                }
                Text(
                    figure.category,
                    style = MaterialTheme.typography.labelSmall,
                    color = StudioTextSecondary,
                    maxLines = 1
                )
            }
            IconButton(
                onClick = onPreview,
                modifier = Modifier.size(28.dp)
            ) {
                Icon(
                    Icons.Default.PlayArrow,
                    contentDescription = "Audition ${figure.displayName}",
                    tint = StudioCyan.copy(alpha = 0.85f),
                    modifier = Modifier.size(17.dp)
                )
            }
        }
    }
}

@Composable
fun GenerationProgressOverlay(
    stage: String,
    detail: String,
    fraction: Float,
    streamedPreview: String,
    startedAtMs: Long = 0L,
    canCancel: Boolean = true,
    onCancel: () -> Unit = {}
) {
    var elapsedSec by remember(startedAtMs) { mutableLongStateOf(0L) }
    LaunchedEffect(startedAtMs) {
        if (startedAtMs <= 0L) return@LaunchedEffect
        while (true) {
            elapsedSec = ((System.currentTimeMillis() - startedAtMs) / 1000L).coerceAtLeast(0L)
            delay(500L)
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xEB090D13))
            .clickable(enabled = false) {},
        contentAlignment = Alignment.Center
    ) {
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .padding(24.dp),
            colors = CardDefaults.cardColors(containerColor = StudioSurface),
            border = BorderStroke(1.dp, StudioAmber.copy(alpha = 0.55f)),
            shape = RoundedCornerShape(22.dp)
        ) {
            Column(
                modifier = Modifier.padding(22.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                AnimatedWaveformBars(
                    active = true,
                    color = StudioAmber,
                    barCount = 7,
                    maxHeight = 32.dp
                )
                Spacer(Modifier.height(14.dp))
                Text(stage, style = MaterialTheme.typography.titleLarge, color = StudioAmber)
                Spacer(Modifier.height(6.dp))
                Text(detail, style = MaterialTheme.typography.bodyMedium, color = StudioTextSecondary)
                Spacer(Modifier.height(14.dp))
                LinearProgressIndicator(
                    progress = { fraction.coerceIn(0f, 1f) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(8.dp)
                        .clip(RoundedCornerShape(4.dp)),
                    color = StudioAmber,
                    trackColor = StudioSurfaceElevated
                )
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        "${(fraction.coerceIn(0f, 1f) * 100).toInt()}%",
                        style = MaterialTheme.typography.labelMedium,
                        color = StudioAmber
                    )
                    if (startedAtMs > 0L) {
                        Text(
                            "${elapsedSec / 60}:${"%02d".format(elapsedSec % 60)} elapsed",
                            style = MaterialTheme.typography.labelMedium,
                            color = StudioTextSecondary
                        )
                    }
                }
                if (streamedPreview.isNotBlank()) {
                    Spacer(Modifier.height(14.dp))
                    Surface(
                        color = StudioSurfaceElevated,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            streamedPreview,
                            style = MaterialTheme.typography.labelMedium,
                            color = StudioTextSecondary,
                            maxLines = 4,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(10.dp)
                        )
                    }
                }
                if (canCancel) {
                    Spacer(Modifier.height(16.dp))
                    OutlinedButton(
                        onClick = onCancel,
                        border = BorderStroke(1.dp, StudioBorder)
                    ) {
                        Text("Cancel", color = StudioTextSecondary)
                    }
                }
            }
        }
    }
}
