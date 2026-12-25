package com.debatecast.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.SystemUpdate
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
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.debatecast.app.BuildConfig
import com.debatecast.app.model.LlmModelTier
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
fun VoicesAndUpdatesScreen(
    vm: DebateViewModel,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val figures by vm.figures.collectAsState()
    val catalogVersion by vm.catalogVersion.collectAsState()
    val modelStatus by vm.modelStatus.collectAsState()
    val storageStats by vm.storageStats.collectAsState()
    val updateInfo by vm.updateInfo.collectAsState()
    val isChecking by vm.isCheckingUpdates.collectAsState()
    val apkProgress by vm.apkDownloadProgress.collectAsState()
    val logLines by vm.logLines.collectAsState()
    val uploadedLogUrl by vm.uploadedLogUrl.collectAsState()
    val isUploadingLogs by vm.isUploadingLogs.collectAsState()

    var repoSlug by remember { mutableStateOf(vm.getGitHubRepoSlug()) }
    var manifestUrl by remember { mutableStateOf(vm.getUpdateManifestUrl()) }
    var showRepoSettings by remember { mutableStateOf(false) }
    var showLogsExpanded by remember { mutableStateOf(false) }
    var showClearModelsConfirm by remember { mutableStateOf(false) }
    var voiceFilter by remember { mutableStateOf("") }

    LaunchedEffect(Unit) {
        vm.refreshStorageStats()
    }

    val filteredVoices = remember(figures, voiceFilter) {
        val q = voiceFilter.trim().lowercase()
        if (q.isEmpty()) figures else figures.filter {
            it.displayName.lowercase().contains(q) ||
                it.bioHint.lowercase().contains(q) ||
                it.category.lowercase().contains(q)
        }
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // Card 1: App & Catalog Updates
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = StudioSurface),
                border = BorderStroke(1.dp, StudioAmber.copy(alpha = 0.5f)),
                shape = RoundedCornerShape(16.dp)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Default.SystemUpdate, contentDescription = null, tint = StudioAmber)
                            Spacer(Modifier.width(10.dp))
                            Column {
                                Text("App & Voice Catalog Updates", style = MaterialTheme.typography.titleMedium)
                                Text(
                                    "DebateCast v${BuildConfig.VERSION_NAME} (code ${BuildConfig.VERSION_CODE}) • Catalog v$catalogVersion",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = StudioTextSecondary
                                )
                            }
                        }
                        IconButton(onClick = { showRepoSettings = !showRepoSettings }) {
                            Icon(
                                if (showRepoSettings) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                                contentDescription = "Update source settings",
                                tint = StudioTextSecondary
                            )
                        }
                    }

                    Spacer(Modifier.height(12.dp))

                    Button(
                        onClick = { vm.checkForUpdates() },
                        enabled = !isChecking && apkProgress == null,
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.buttonColors(containerColor = StudioAmber)
                    ) {
                        if (isChecking) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                                color = Color(0xFF0F172A)
                            )
                            Spacer(Modifier.width(8.dp))
                            Text("Checking update manifest...", fontWeight = FontWeight.Bold)
                        } else {
                            Icon(Icons.Default.SystemUpdate, contentDescription = null)
                            Spacer(Modifier.width(8.dp))
                            Text("Check for Updates", fontWeight = FontWeight.Bold)
                        }
                    }

                    apkProgress?.let { p ->
                        Spacer(Modifier.height(10.dp))
                        Text("Downloading APK update (${(p * 100).toInt()}%)...", style = MaterialTheme.typography.labelMedium, color = StudioCyan)
                        Spacer(Modifier.height(4.dp))
                        LinearProgressIndicator(
                            progress = { p },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(8.dp)
                                .clip(RoundedCornerShape(4.dp)),
                            color = StudioCyan
                        )
                    }

                    updateInfo?.let { info ->
                        Spacer(Modifier.height(10.dp))
                        if (info.hasAppUpdate) {
                            Text(
                                "New version v${info.latestVersion} is ready!",
                                style = MaterialTheme.typography.bodyMedium,
                                color = StudioEmerald,
                                fontWeight = FontWeight.SemiBold
                            )
                            if (info.releaseNotes.isNotBlank()) {
                                Spacer(Modifier.height(4.dp))
                                Text(info.releaseNotes, style = MaterialTheme.typography.labelMedium, color = StudioTextSecondary)
                            }
                            Spacer(Modifier.height(8.dp))
                            Button(
                                onClick = { vm.installAvailableUpdate() },
                                enabled = apkProgress == null,
                                modifier = Modifier.fillMaxWidth(),
                                colors = ButtonDefaults.buttonColors(containerColor = StudioEmerald)
                            ) {
                                Text("Download & Install v${info.latestVersion}", color = Color(0xFF062116), fontWeight = FontWeight.Bold)
                            }
                        } else if (info.error != null) {
                            Text(info.error, style = MaterialTheme.typography.labelMedium, color = StudioRose)
                        } else {
                            Text(
                                if (info.catalogUpdated) {
                                    "Voice catalog updated to v${info.catalogVersion}! App is up to date."
                                } else {
                                    "You are running the latest version (v${info.currentVersion})."
                                },
                                style = MaterialTheme.typography.labelMedium,
                                color = StudioEmerald
                            )
                        }
                    }

                    AnimatedVisibility(visible = showRepoSettings) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Spacer(Modifier.height(4.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                OutlinedTextField(
                                    value = manifestUrl,
                                    onValueChange = { manifestUrl = it },
                                    label = { Text("Update Manifest URL") },
                                    singleLine = true,
                                    modifier = Modifier.weight(1f)
                                )
                                OutlinedButton(onClick = { vm.setUpdateManifestUrl(manifestUrl) }) {
                                    Text("Save")
                                }
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                OutlinedTextField(
                                    value = repoSlug,
                                    onValueChange = { repoSlug = it },
                                    label = { Text("Fallback GitHub Repo (owner/repo)") },
                                    singleLine = true,
                                    modifier = Modifier.weight(1f)
                                )
                                OutlinedButton(onClick = { vm.setGitHubRepoSlug(repoSlug) }) {
                                    Text("Save")
                                }
                            }
                        }
                    }
                }
            }
        }

        // Card 2: On-Device AI Models & Storage Breakdown
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = StudioSurface),
                border = BorderStroke(1.dp, StudioBorder),
                shape = RoundedCornerShape(16.dp)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Storage, contentDescription = null, tint = StudioCyan, modifier = Modifier.size(20.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("On-Device AI Models & Storage", style = MaterialTheme.typography.titleMedium)
                    }
                    Spacer(Modifier.height(10.dp))

                    // Storage metrics strip
                    Surface(
                        color = StudioSurfaceElevated,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            StoragePill("Script LLM", formatBytes(storageStats.llmBytes))
                            StoragePill("Voice Engine", formatBytes(storageStats.voiceEngineBytes))
                            StoragePill("Episodes", formatBytes(storageStats.episodesBytes))
                            StoragePill("Phone Free", formatBytes(storageStats.freeDeviceBytes), StudioEmerald)
                        }
                    }

                    Spacer(Modifier.height(10.dp))
                    Text(
                        "Voice Cloning Engine (ZipVoice INT8): " +
                            if (modelStatus.ttsReady) "Installed ✓" else "Not downloaded (162 MB)",
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (modelStatus.ttsReady) StudioEmerald else StudioAmber
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "Speaker Verification (3D-Speaker CAM++): " +
                            if (modelStatus.speakerEmbeddingReady) "Installed ✓" else "Auto-downloads on first host (28 MB)",
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (modelStatus.speakerEmbeddingReady) StudioEmerald else StudioTextSecondary
                    )
                    Spacer(Modifier.height(8.dp))
                    LlmModelTier.entries.forEach { tier ->
                        val selected = tier == modelStatus.llmTier
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = if (selected) StudioSurfaceElevated else Color.Transparent,
                            border = BorderStroke(1.dp, if (selected) StudioAmber else StudioBorder),
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 4.dp)
                                .clickable { vm.selectLlmTier(tier) }
                        ) {
                            Row(
                                modifier = Modifier.padding(12.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column {
                                    Text(tier.displayName, fontWeight = FontWeight.Medium)
                                    Text(tier.sizeLabel, style = MaterialTheme.typography.labelMedium, color = StudioTextSecondary)
                                }
                                Text(
                                    if (selected && modelStatus.llmReady) "Ready ✓" else if (selected) "Selected" else "Switch",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = if (selected && modelStatus.llmReady) StudioEmerald else StudioAmber
                                )
                            }
                        }
                    }

                    Spacer(Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (!modelStatus.allModelsReady) {
                            Button(
                                onClick = { vm.downloadLocalModels() },
                                enabled = !modelStatus.isDownloading,
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Default.CloudDownload, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Download")
                            }
                        }
                        OutlinedButton(
                            onClick = { showClearModelsConfirm = true },
                            enabled = !modelStatus.isDownloading
                        ) {
                            Text("Clear Models", color = StudioRose)
                        }
                    }
                }
            }
        }

        // Card 3: Collapsible Diagnostic Logs
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = StudioSurface),
                border = BorderStroke(1.dp, StudioCyan.copy(alpha = 0.4f)),
                shape = RoundedCornerShape(16.dp)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { showLogsExpanded = !showLogsExpanded },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Default.BugReport, contentDescription = null, tint = StudioCyan)
                            Spacer(Modifier.width(8.dp))
                            Column {
                                Text("Diagnostic Logs", style = MaterialTheme.typography.titleMedium)
                                Text(
                                    "${logLines.size} recorded events • Tap to ${if (showLogsExpanded) "hide" else "inspect"}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = StudioTextSecondary
                                )
                            }
                        }
                        Icon(
                            if (showLogsExpanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                            contentDescription = "Toggle logs",
                            tint = StudioTextSecondary
                        )
                    }

                    AnimatedVisibility(visible = showLogsExpanded) {
                        Column {
                            Spacer(Modifier.height(10.dp))
                            Surface(
                                color = StudioSurfaceElevated,
                                shape = RoundedCornerShape(10.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                val previewText = if (logLines.isEmpty()) {
                                    "No logs recorded yet."
                                } else {
                                    logLines.takeLast(14).joinToString("\n")
                                }
                                Text(
                                    previewText,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 11.sp,
                                    lineHeight = 15.sp,
                                    color = StudioTextSecondary,
                                    modifier = Modifier.padding(10.dp)
                                )
                            }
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
                                    Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(15.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("Copy")
                                }
                                Button(
                                    onClick = {
                                        vm.uploadDiagnosticLogs { url ->
                                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                            cm.setPrimaryClip(ClipData.newPlainText("DebateCast Log URL", url))
                                        }
                                    },
                                    enabled = !isUploadingLogs && logLines.isNotEmpty(),
                                    colors = ButtonDefaults.buttonColors(containerColor = StudioCyan),
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Icon(Icons.Default.Share, contentDescription = null, tint = Color(0xFF082F49), modifier = Modifier.size(15.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text(
                                        if (isUploadingLogs) "Uploading..." else "Upload Link",
                                        color = Color(0xFF082F49),
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                                TextButton(onClick = { vm.clearLogs() }) {
                                    Text("Clear", color = StudioTextSecondary)
                                }
                            }
                            uploadedLogUrl?.let { url ->
                                Spacer(Modifier.height(8.dp))
                                Text(
                                    "Shareable log link (copied): $url",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = StudioCyan
                                )
                            }
                        }
                    }
                }
            }
        }

        // Section 4: Searchable Voice Library
        item {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "Voice Library (${figures.size} speakers)",
                    style = MaterialTheme.typography.titleMedium
                )
                OutlinedTextField(
                    value = voiceFilter,
                    onValueChange = { voiceFilter = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    placeholder = { Text("Search voice library...") },
                    leadingIcon = { Icon(Icons.Default.Search, contentDescription = null, tint = StudioTextSecondary, modifier = Modifier.size(18.dp)) },
                    trailingIcon = {
                        if (voiceFilter.isNotEmpty()) {
                            IconButton(onClick = { voiceFilter = "" }) {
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

        items(filteredVoices, key = { it.id }) { fig ->
            val cached = vm.isVoiceCached(fig.id)
            Card(
                colors = CardDefaults.cardColors(containerColor = StudioSurface),
                border = BorderStroke(1.dp, StudioBorder),
                shape = RoundedCornerShape(14.dp)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(fig.displayName, fontWeight = FontWeight.SemiBold)
                            if (fig.verified) {
                                Spacer(Modifier.width(4.dp))
                                Icon(Icons.Default.Verified, contentDescription = null, tint = StudioEmerald, modifier = Modifier.size(14.dp))
                            }
                            if (cached) {
                                Spacer(Modifier.width(6.dp))
                                Text("Cached", style = MaterialTheme.typography.labelSmall, color = StudioEmerald)
                            }
                        }
                        Text(
                            fig.bioHint.ifBlank { fig.category },
                            style = MaterialTheme.typography.labelMedium,
                            color = StudioTextSecondary
                        )
                    }
                    IconButton(onClick = { vm.previewVoiceSample(fig) }) {
                        Icon(Icons.Default.PlayArrow, contentDescription = "Preview voice sample", tint = StudioCyan)
                    }
                    if (cached) {
                        IconButton(onClick = { vm.refreshVoiceSample(fig) }) {
                            Icon(Icons.Default.Refresh, contentDescription = "Re-download voice sample", tint = StudioTextSecondary, modifier = Modifier.size(18.dp))
                        }
                    }
                    if (fig.isCustom) {
                        IconButton(onClick = { vm.removeCustomFigure(fig.id) }) {
                            Icon(Icons.Default.Delete, contentDescription = "Remove", tint = StudioRose)
                        }
                    }
                }
            }
        }
    }

    // Guarded Clear Models Confirmation Dialog
    if (showClearModelsConfirm) {
        AlertDialog(
            onDismissRequest = { showClearModelsConfirm = false },
            containerColor = StudioSurface,
            title = { Text("Clear Local AI Models?") },
            text = {
                Text(
                    "This deletes Gemma 4 and ZipVoice (~${formatBytes(storageStats.llmBytes + storageStats.voiceEngineBytes)}) from your phone. Your saved episodes will NOT be deleted, and you can re-download models anytime for free.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = StudioTextSecondary
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        vm.deleteAllModels()
                        showClearModelsConfirm = false
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = StudioRose)
                ) {
                    Text("Clear Models", color = Color(0xFF1F0A0F), fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearModelsConfirm = false }) { Text("Cancel") }
            }
        )
    }
}

@Composable
private fun StoragePill(
    label: String,
    value: String,
    valueColor: Color = Color.Unspecified
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            value,
            style = MaterialTheme.typography.titleSmall,
            color = if (valueColor == Color.Unspecified) MaterialTheme.colorScheme.onSurface else valueColor
        )
        Text(
            label,
            style = MaterialTheme.typography.labelSmall,
            color = StudioTextSecondary
        )
    }
}

private fun formatBytes(bytes: Long): String {
    if (bytes <= 0L) return "0 MB"
    val gb = bytes / (1024.0 * 1024.0 * 1024.0)
    if (gb >= 1.0) return String.format(Locale.US, "%.1f GB", gb)
    val mb = bytes / (1024.0 * 1024.0)
    return String.format(Locale.US, "%.0f MB", mb)
}
