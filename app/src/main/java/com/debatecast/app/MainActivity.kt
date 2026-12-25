package com.debatecast.app

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Color as AndroidColor
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Headphones
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.People
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.RecordVoiceOver
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.debatecast.app.ui.DebateViewModel
import com.debatecast.app.ui.EpisodePlayerScreen
import com.debatecast.app.ui.EpisodesScreen
import com.debatecast.app.ui.HostsScreen
import com.debatecast.app.ui.ScriptReviewScreen
import com.debatecast.app.ui.StudioScreen
import com.debatecast.app.ui.VoicesAndUpdatesScreen
import com.debatecast.app.ui.theme.AnimatedWaveformBars
import com.debatecast.app.ui.theme.DebateCastTheme
import com.debatecast.app.ui.theme.StudioAmber
import com.debatecast.app.ui.theme.StudioBorder
import com.debatecast.app.ui.theme.StudioCyan
import com.debatecast.app.ui.theme.StudioEmerald
import com.debatecast.app.ui.theme.StudioObsidian
import com.debatecast.app.ui.theme.StudioSurface
import com.debatecast.app.ui.theme.StudioSurfaceElevated
import com.debatecast.app.ui.theme.StudioTextSecondary

class MainActivity : ComponentActivity() {

    private val viewModel: DebateViewModel by viewModels()

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* Notification permission is optional; foreground service still works */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT)
        )

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        setContent {
            DebateCastTheme {
                DebateCastRoot(vm = viewModel)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DebateCastRoot(vm: DebateViewModel) {
    var selectedTab by rememberSaveable { mutableIntStateOf(0) }
    val episodes by vm.episodes.collectAsState()
    val hosts by vm.hosts.collectAsState()
    val modelStatus by vm.modelStatus.collectAsState()
    val activeReviewId by vm.activeReviewEpisodeId.collectAsState()
    val activePlayerId by vm.activePlayerEpisodeId.collectAsState()
    val playback by vm.playbackState.collectAsState()
    val snackbarMsg by vm.snackbarMessage.collectAsState()
    val snackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(snackbarMsg) {
        snackbarMsg?.let { msg ->
            snackbarHostState.showSnackbar(msg)
            vm.consumeSnackbar()
        }
    }

    // Fullscreen Script Review & Editor
    val reviewEpisode = activeReviewId?.let { id -> episodes.firstOrNull { it.id == id } }
    if (reviewEpisode != null) {
        ScriptReviewScreen(
            episode = reviewEpisode,
            vm = vm,
            onBack = { vm.openScriptReview(null) }
        )
        return
    }

    // Fullscreen Podcast Player
    val playerEpisode = activePlayerId?.let { id -> episodes.firstOrNull { it.id == id } }
    if (playerEpisode != null) {
        EpisodePlayerScreen(
            episode = playerEpisode,
            vm = vm,
            onBack = { vm.openPlayer(null) }
        )
        return
    }

    // System back button returns to Studio tab before exiting app
    BackHandler(enabled = selectedTab != 0) {
        selectedTab = 0
    }

    Scaffold(
        containerColor = StudioObsidian,
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(containerColor = StudioSurface),
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .size(30.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(StudioAmber.copy(alpha = 0.16f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                Icons.Default.Mic,
                                contentDescription = null,
                                tint = StudioAmber,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                        Spacer(Modifier.width(10.dp))
                        Column {
                            Text("DebateCast", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Box(
                                    modifier = Modifier
                                        .size(6.dp)
                                        .clip(CircleShape)
                                        .background(if (modelStatus.allModelsReady) StudioEmerald else StudioAmber)
                                )
                                Spacer(Modifier.width(5.dp))
                                Text(
                                    if (modelStatus.allModelsReady) "On-Device AI Ready" else "Setup Needed",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (modelStatus.allModelsReady) StudioEmerald else StudioAmber
                                )
                            }
                        }
                    }
                },
                actions = {
                    IconButton(onClick = {
                        selectedTab = 3
                        vm.checkForUpdates()
                    }) {
                        Icon(
                            Icons.Default.SystemUpdate,
                            contentDescription = "Check for Updates",
                            tint = StudioAmber
                        )
                    }
                }
            )
        },
        bottomBar = {
            Column {
                // Rich Mini-Player strip with progress bar & speaker status
                if (playback.episodeId != null) {
                    val prog = if (playback.durationMs > 0L) {
                        (playback.positionMs.toFloat() / playback.durationMs.toFloat()).coerceIn(0f, 1f)
                    } else 0f
                    Surface(
                        color = StudioSurfaceElevated,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                if (!playback.isSamplePreview) {
                                    vm.openPlayer(playback.episodeId)
                                }
                            }
                    ) {
                        Column {
                            LinearProgressIndicator(
                                progress = { prog },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(2.5.dp),
                                color = StudioAmber,
                                trackColor = StudioBorder
                            )
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                AnimatedWaveformBars(
                                    active = playback.isPlaying,
                                    color = StudioCyan,
                                    barCount = 4,
                                    maxHeight = 18.dp
                                )
                                Spacer(Modifier.width(10.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        playback.title,
                                        style = MaterialTheme.typography.titleSmall,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    if (playback.activeSpeakerName.isNotBlank()) {
                                        Text(
                                            playback.activeSpeakerName,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = StudioCyan,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                                IconButton(onClick = { vm.togglePlayPause() }, modifier = Modifier.size(36.dp)) {
                                    Icon(
                                        if (playback.isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                                        contentDescription = "Play/Pause",
                                        tint = StudioAmber
                                    )
                                }
                                IconButton(onClick = { vm.stopPlayback() }, modifier = Modifier.size(32.dp)) {
                                    Icon(
                                        Icons.Default.Close,
                                        contentDescription = "Close player",
                                        tint = StudioTextSecondary,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                        }
                    }
                }

                NavigationBar(containerColor = StudioSurface) {
                    val navColors = NavigationBarItemDefaults.colors(
                        selectedIconColor = StudioAmber,
                        selectedTextColor = StudioAmber,
                        indicatorColor = StudioAmber.copy(alpha = 0.14f),
                        unselectedIconColor = StudioTextSecondary,
                        unselectedTextColor = StudioTextSecondary
                    )
                    NavigationBarItem(
                        selected = selectedTab == 0,
                        onClick = { selectedTab = 0 },
                        colors = navColors,
                        icon = { Icon(Icons.Default.Mic, contentDescription = null) },
                        label = { Text("Studio") }
                    )
                    NavigationBarItem(
                        selected = selectedTab == 1,
                        onClick = { selectedTab = 1 },
                        colors = navColors,
                        icon = { Icon(Icons.Default.People, contentDescription = null) },
                        label = { Text(if (hosts.isEmpty()) "Hosts" else "Hosts (${hosts.size})") }
                    )
                    NavigationBarItem(
                        selected = selectedTab == 2,
                        onClick = { selectedTab = 2 },
                        colors = navColors,
                        icon = { Icon(Icons.Default.Headphones, contentDescription = null) },
                        label = { Text(if (episodes.isEmpty()) "Episodes" else "Episodes (${episodes.size})") }
                    )
                    NavigationBarItem(
                        selected = selectedTab == 3,
                        onClick = {
                            vm.refreshStorageStats()
                            selectedTab = 3
                        },
                        colors = navColors,
                        icon = { Icon(Icons.Default.RecordVoiceOver, contentDescription = null) },
                        label = { Text("App") }
                    )
                }
            }
        }
    ) { padding ->
        val mod = Modifier.padding(padding)
        when (selectedTab) {
            0 -> StudioScreen(vm = vm, modifier = mod, onCreateHost = { selectedTab = 1 })
            1 -> HostsScreen(vm = vm, modifier = mod)
            2 -> EpisodesScreen(vm = vm, modifier = mod)
            else -> VoicesAndUpdatesScreen(vm = vm, modifier = mod)
        }
    }
}
