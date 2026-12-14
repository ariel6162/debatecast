package com.debatecast.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.debatecast.app.MainActivity

/**
 * Foreground Service with a partial WakeLock so Samsung One UI never suspends
 * multi-minute local model downloads, LLM script generation, or Pocket TTS voice cloning.
 */
class EpisodeGenerationService : Service() {

    companion object {
        private const val CHANNEL_ID = "debatecast_generation"
        private const val NOTIF_ID = 4101
        private const val ACTION_START = "com.debatecast.app.action.START_FG"
        private const val ACTION_UPDATE = "com.debatecast.app.action.UPDATE_FG"
        private const val ACTION_STOP = "com.debatecast.app.action.STOP_FG"
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_DETAIL = "detail"
        private const val EXTRA_PROGRESS = "progress"

        fun start(context: Context, title: String, detail: String) {
            val intent = Intent(context, EpisodeGenerationService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_DETAIL, detail)
                putExtra(EXTRA_PROGRESS, 0)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun update(context: Context, title: String, detail: String, progressPercent: Int) {
            val intent = Intent(context, EpisodeGenerationService::class.java).apply {
                action = ACTION_UPDATE
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_DETAIL, detail)
                putExtra(EXTRA_PROGRESS, progressPercent.coerceIn(0, 100))
            }
            try {
                context.startService(intent)
            } catch (_: Exception) {
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, EpisodeGenerationService::class.java).apply {
                action = ACTION_STOP
            }
            try {
                context.startService(intent)
            } catch (_: Exception) {
            }
        }
    }

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                releaseWakeLock()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                acquireWakeLock()
                val title = intent.getStringExtra(EXTRA_TITLE) ?: "DebateCast Studio"
                val detail = intent.getStringExtra(EXTRA_DETAIL) ?: "Working locally on device..."
                val progress = intent.getIntExtra(EXTRA_PROGRESS, 0)
                val notif = buildNotification(title, detail, progress)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(
                        NOTIF_ID,
                        notif,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                    )
                } else {
                    startForeground(NOTIF_ID, notif)
                }
            }
            ACTION_UPDATE -> {
                val title = intent.getStringExtra(EXTRA_TITLE) ?: "DebateCast Studio"
                val detail = intent.getStringExtra(EXTRA_DETAIL) ?: "Processing..."
                val progress = intent.getIntExtra(EXTRA_PROGRESS, 0)
                val mgr = getSystemService(NotificationManager::class.java)
                mgr.notify(NOTIF_ID, buildNotification(title, detail, progress))
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        releaseWakeLock()
        super.onDestroy()
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(PowerManager::class.java)
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DebateCast::LocalInference").apply {
            setReferenceCounted(false)
            acquire(25 * 60 * 1000L) // Safety timeout 25 min
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {
        }
        wakeLock = null
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "DebateCast Local Generation",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Shows progress for local AI model downloads and podcast voicing"
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(title: String, detail: String, progress: Int): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(detail)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, progress, progress <= 0)
            .setContentIntent(openIntent)
            .build()
    }
}
