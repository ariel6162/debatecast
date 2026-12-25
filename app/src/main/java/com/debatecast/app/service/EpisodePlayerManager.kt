package com.debatecast.app.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.os.Build
import com.debatecast.app.model.Episode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File

data class PlaybackState(
    val episodeId: String? = null,
    val title: String = "",
    val activeSpeakerName: String = "",
    val isPlaying: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val speed: Float = 1.0f,
    val activeTurnIndex: Int = -1,
    val isSamplePreview: Boolean = false
)

/**
 * Production podcast player manager:
 * - Proper Android AudioFocus handling (pauses on calls/media, ducks on notifications)
 * - Auto-pauses when Bluetooth earbuds or headphones disconnect (ACTION_AUDIO_BECOMING_NOISY)
 * - Saves and restores playback position per episode
 * - Tracks live active turn & speaker name for synced transcript highlighting
 */
class EpisodePlayerManager(private val context: Context) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val prefs = context.getSharedPreferences("debatecast_playback", Context.MODE_PRIVATE)

    private var mediaPlayer: MediaPlayer? = null
    private var tickerJob: Job? = null
    private var currentEpisode: Episode? = null
    private var audioFocusRequest: AudioFocusRequest? = null
    private var noisyReceiverRegistered = false
    private var pausedByTransientFocusLoss = false

    private val _state = MutableStateFlow(PlaybackState())
    val state: StateFlow<PlaybackState> = _state.asStateFlow()

    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                pauseInternal(transientLoss = false)
            }
        }
    }

    private val focusChangeListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> pauseInternal(transientLoss = false)
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> pauseInternal(transientLoss = true)
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                try {
                    mediaPlayer?.setVolume(0.25f, 0.25f)
                } catch (_: Exception) {
                }
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                try {
                    mediaPlayer?.setVolume(1.0f, 1.0f)
                } catch (_: Exception) {
                }
                if (pausedByTransientFocusLoss) {
                    pausedByTransientFocusLoss = false
                    resume()
                }
            }
        }
    }

    fun getSavedPositionMs(episodeId: String): Long =
        prefs.getLong("pos_$episodeId", 0L)

    private fun savePositionMs(episodeId: String, positionMs: Long, durationMs: Long) {
        if (_state.value.isSamplePreview) return
        val valueToSave = if (durationMs > 3000L && positionMs >= durationMs - 2000L) 0L else positionMs
        prefs.edit().putLong("pos_$episodeId", valueToSave).apply()
    }

    fun playEpisode(episode: Episode, startAtMs: Long? = null) {
        val path = episode.audioPath ?: return
        val file = File(path)
        if (!file.exists()) return

        if (currentEpisode?.id == episode.id && mediaPlayer != null && !_state.value.isSamplePreview) {
            if (startAtMs != null) seekTo(startAtMs)
            resume()
            return
        }

        val resolvedStart = startAtMs ?: getSavedPositionMs(episode.id)
        stop()
        currentEpisode = episode
        startFile(
            file = file,
            episodeId = episode.id,
            title = "AI voices • ${episode.title}",
            startAtMs = resolvedStart,
            isSamplePreview = false
        )
    }

    fun playVoiceSample(file: File, label: String) {
        if (!file.exists()) return
        stop()
        currentEpisode = null
        startFile(
            file = file,
            episodeId = "sample_${file.name}",
            title = "Voice Sample: $label",
            startAtMs = 0L,
            isSamplePreview = true
        )
    }

    private fun requestAudioFocus(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attrs)
                .setWillPauseWhenDucked(false)
                .setOnAudioFocusChangeListener(focusChangeListener)
                .build()
            audioFocusRequest = req
            audioManager.requestAudioFocus(req) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        } else {
            @Suppress("DEPRECATION")
            audioManager.requestAudioFocus(
                focusChangeListener,
                AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN
            ) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }
    }

    private fun abandonAudioFocus() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            audioFocusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
            audioFocusRequest = null
        } else {
            @Suppress("DEPRECATION")
            audioManager.abandonAudioFocus(focusChangeListener)
        }
    }

    private fun registerNoisyReceiver() {
        if (noisyReceiverRegistered) return
        try {
            val filter = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(noisyReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                context.registerReceiver(noisyReceiver, filter)
            }
            noisyReceiverRegistered = true
        } catch (_: Exception) {
        }
    }

    private fun unregisterNoisyReceiver() {
        if (!noisyReceiverRegistered) return
        try {
            context.unregisterReceiver(noisyReceiver)
        } catch (_: Exception) {
        }
        noisyReceiverRegistered = false
    }

    private fun startFile(
        file: File,
        episodeId: String,
        title: String,
        startAtMs: Long,
        isSamplePreview: Boolean
    ) {
        try {
            requestAudioFocus()
            registerNoisyReceiver()
            val mp = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                setDataSource(file.absolutePath)
                prepare()
                val safeStart = startAtMs.coerceIn(0L, (duration - 500).coerceAtLeast(0).toLong())
                if (safeStart > 0L) seekTo(safeStart.toInt())
                val speed = _state.value.speed
                if (speed != 1.0f && !isSamplePreview) {
                    playbackParams = PlaybackParams().setSpeed(speed)
                }
                setOnCompletionListener {
                    val dur = duration.toLong()
                    savePositionMs(episodeId, dur, dur)
                    _state.value = _state.value.copy(
                        isPlaying = false,
                        positionMs = dur
                    )
                    tickerJob?.cancel()
                    abandonAudioFocus()
                }
                start()
            }
            mediaPlayer = mp
            val dur = mp.duration.toLong().coerceAtLeast(1L)
            val safeStart = startAtMs.coerceIn(0L, dur)
            val turnIdx = findActiveTurnIndex(safeStart)
            _state.value = PlaybackState(
                episodeId = episodeId,
                title = title,
                activeSpeakerName = resolveSpeakerName(turnIdx, safeStart, isSamplePreview),
                isPlaying = true,
                positionMs = safeStart,
                durationMs = dur,
                speed = if (isSamplePreview) 1.0f else _state.value.speed,
                activeTurnIndex = turnIdx,
                isSamplePreview = isSamplePreview
            )
            startTicker()
        } catch (_: Exception) {
            stop()
        }
    }

    private fun pauseInternal(transientLoss: Boolean) {
        val mp = mediaPlayer ?: return
        if (mp.isPlaying) {
            pausedByTransientFocusLoss = transientLoss
            mp.pause()
            tickerJob?.cancel()
            val pos = mp.currentPosition.toLong()
            _state.value.episodeId?.let { savePositionMs(it, pos, mp.duration.toLong()) }
            _state.value = _state.value.copy(isPlaying = false, positionMs = pos)
        }
    }

    fun togglePlayPause() {
        val mp = mediaPlayer ?: return
        if (mp.isPlaying) {
            pauseInternal(transientLoss = false)
            abandonAudioFocus()
        } else {
            resume()
        }
    }

    fun resume() {
        val mp = mediaPlayer ?: return
        if (!mp.isPlaying) {
            pausedByTransientFocusLoss = false
            requestAudioFocus()
            registerNoisyReceiver()
            mp.setVolume(1.0f, 1.0f)
            mp.start()
            _state.value = _state.value.copy(isPlaying = true)
            startTicker()
        }
    }

    fun seekTo(positionMs: Long) {
        val mp = mediaPlayer ?: return
        val dur = mp.duration.toLong().coerceAtLeast(0L)
        val clamped = positionMs.coerceIn(0L, dur)
        mp.seekTo(clamped.toInt())
        val idx = findActiveTurnIndex(clamped)
        _state.value.episodeId?.let { savePositionMs(it, clamped, dur) }
        _state.value = _state.value.copy(
            positionMs = clamped,
            activeTurnIndex = idx,
            activeSpeakerName = resolveSpeakerName(idx, clamped, _state.value.isSamplePreview)
        )
    }

    fun skipBy(deltaMs: Long) {
        seekTo(_state.value.positionMs + deltaMs)
    }

    fun setSpeed(speed: Float) {
        val clamped = speed.coerceIn(0.75f, 1.75f)
        try {
            mediaPlayer?.let { mp ->
                val wasPlaying = mp.isPlaying
                mp.playbackParams = PlaybackParams().setSpeed(clamped)
                if (!wasPlaying) mp.pause()
            }
        } catch (_: Exception) {
        }
        _state.value = _state.value.copy(speed = clamped)
    }

    fun stop() {
        tickerJob?.cancel()
        tickerJob = null
        pausedByTransientFocusLoss = false
        try {
            val mp = mediaPlayer
            if (mp != null) {
                val id = _state.value.episodeId
                if (id != null && !_state.value.isSamplePreview) {
                    savePositionMs(id, mp.currentPosition.toLong(), mp.duration.toLong())
                }
                mp.stop()
            }
        } catch (_: Exception) {
        }
        try {
            mediaPlayer?.release()
        } catch (_: Exception) {
        }
        mediaPlayer = null
        currentEpisode = null
        abandonAudioFocus()
        unregisterNoisyReceiver()
        _state.value = PlaybackState(speed = _state.value.speed)
    }

    private fun startTicker() {
        tickerJob?.cancel()
        tickerJob = scope.launch {
            var tickCount = 0
            while (isActive) {
                val mp = mediaPlayer ?: break
                if (mp.isPlaying) {
                    val pos = mp.currentPosition.toLong()
                    val dur = mp.duration.toLong().coerceAtLeast(1L)
                    val idx = findActiveTurnIndex(pos)
                    _state.value = _state.value.copy(
                        positionMs = pos,
                        durationMs = dur,
                        activeTurnIndex = idx,
                        activeSpeakerName = resolveSpeakerName(idx, pos, _state.value.isSamplePreview)
                    )
                    if (++tickCount % 15 == 0) {
                        _state.value.episodeId?.let { savePositionMs(it, pos, dur) }
                    }
                }
                delay(200L)
            }
        }
    }

    private fun resolveSpeakerName(turnIndex: Int, positionMs: Long, isSample: Boolean): String {
        if (isSample) return "Voice Preview"
        val turns = currentEpisode?.turns ?: return ""
        val matched = turns.getOrNull(turnIndex)
        if (matched != null) return matched.speakerName
        val firstSpoken = turns.firstOrNull { it.isSpoken && it.endMs > it.startMs }
        if (firstSpoken != null && positionMs < firstSpoken.startMs) {
            return "Intro • AI-generated voices"
        }
        val lastSpoken = turns.lastOrNull { it.isSpoken && it.endMs > it.startMs }
        if (lastSpoken != null && positionMs > lastSpoken.endMs) {
            return "Outro • AI-generated voices"
        }
        return ""
    }

    private fun findActiveTurnIndex(positionMs: Long): Int {
        val turns = currentEpisode?.turns ?: return -1
        val exact = turns.indexOfFirst { it.isSpoken && it.endMs > it.startMs && positionMs >= it.startMs && positionMs <= it.endMs }
        if (exact >= 0) return exact
        val firstSpoken = turns.firstOrNull { it.isSpoken && it.endMs > it.startMs }
        if (firstSpoken != null && positionMs < firstSpoken.startMs) return -1
        val lastSpoken = turns.lastOrNull { it.isSpoken && it.endMs > it.startMs }
        if (lastSpoken != null && positionMs > lastSpoken.endMs) return -1
        return turns.indexOfLast { it.isSpoken && it.endMs > it.startMs && positionMs >= it.startMs }
    }
}
