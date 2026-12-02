package com.alpaca.bot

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
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

object BotEngineController {
    private val fallbackScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var directEngine: BotEngine? = null
    @Volatile private var directWakeLock: PowerManager.WakeLock? = null

    fun start(ctx: Context) {
        val appCtx = ctx.applicationContext
        stopDirectOnly(preserveCompleted = false)
        val startIntent = Intent(appCtx, BotForegroundService::class.java).apply {
            action = BotForegroundService.ACTION_START
        }
        try {
            ContextCompat.startForegroundService(appCtx, startIntent)
        } catch (_: Exception) {
            // Fallback for strict OEM background FGS blocks (e.g., Vivo FuntouchOS when started from floating overlay)
            startDirectFallback(appCtx)
        }
    }

    fun stop(ctx: Context, preserveCompleted: Boolean = false) {
        val appCtx = ctx.applicationContext
        stopDirectOnly(preserveCompleted = preserveCompleted)
        try {
            val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(BotForegroundService.NOTIF_ID)
        } catch (_: Exception) {}
        try {
            val stopIntent = Intent(appCtx, BotForegroundService::class.java).apply {
                action = BotForegroundService.ACTION_STOP
            }
            appCtx.startService(stopIntent)
        } catch (_: Exception) {
            try {
                appCtx.stopService(Intent(appCtx, BotForegroundService::class.java))
            } catch (_: Exception) {}
        }
    }

    private fun startDirectFallback(appCtx: Context) {
        val cfg = BotConfig.load(appCtx)
        acquireDirectWakeLock(appCtx)
        BotForegroundService.ensureChannel(appCtx)
        BotForegroundService.postLiveNotif(appCtx, "Connecting...", 0, 0, indeterminate = true)

        directEngine?.stop(preserveCompletedState = false)
        directEngine = BotEngine(cfg).also { eng ->
            eng.start(
                scope = fallbackScope,
                onStatusUpdate = { statusText, cleared, total ->
                    BotLogBus.setStatus(statusText)
                    val indet = (total <= 0) && (statusText.contains("Connecting") || statusText.contains("Solving") || statusText.contains("Planning"))
                    BotForegroundService.postLiveNotif(appCtx, statusText, cleared, total, indeterminate = indet)
                },
                onMatchAutoStop = { _ ->
                    stopDirectOnly(preserveCompleted = true)
                    BotForegroundService.cancelAllNotifs(appCtx)
                }
            )
        }
    }

    private fun acquireDirectWakeLock(appCtx: Context) {
        releaseDirectWakeLock()
        try {
            val pm = appCtx.getSystemService(Context.POWER_SERVICE) as PowerManager
            directWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AlpacaPro::DirectWakeLock").apply {
                setReferenceCounted(false)
                acquire(4L * 60L * 60L * 1000L)
            }
        } catch (_: Exception) {}
    }

    private fun releaseDirectWakeLock() {
        try {
            if (directWakeLock?.isHeld == true) directWakeLock?.release()
        } catch (_: Exception) {}
        directWakeLock = null
    }

    private fun stopDirectOnly(preserveCompleted: Boolean) {
        directEngine?.stop(preserveCompletedState = preserveCompleted)
        directEngine = null
        releaseDirectWakeLock()
    }
}

class BotForegroundService : Service() {

    companion object {
        const val ACTION_START = "com.alpaca.bot.ACTION_START"
        const val ACTION_STOP = "com.alpaca.bot.ACTION_STOP"
        const val CHANNEL_ID = "alpaca_pro_channel"
        const val NOTIF_ID = 4501

        fun ensureChannel(ctx: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val ch = NotificationChannel(
                    CHANNEL_ID,
                    "Alpaca Pro Live Progress",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Shows live match progress only while active"
                    setShowBadge(false)
                }
                val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.createNotificationChannel(ch)
            }
        }

        fun buildProgressNotification(
            ctx: Context,
            text: String,
            cleared: Int,
            total: Int,
            indeterminate: Boolean
        ): Notification {
            val openIntent = Intent(ctx, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            val openPi = PendingIntent.getActivity(ctx, 0, openIntent, piFlags)

            val stopIntent = Intent(ctx, BotForegroundService::class.java).apply { action = ACTION_STOP }
            val stopPi = PendingIntent.getService(ctx, 1, stopIntent, piFlags)

            val title = if (total > 0) {
                val pct = ((cleared * 100) / total).coerceIn(0, 100)
                "Alpaca Pro • $pct%"
            } else {
                "Alpaca Pro"
            }

            val builder = NotificationCompat.Builder(ctx, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_bot_notif)
                .setContentTitle(title)
                .setContentText(text)
                .setOnlyAlertOnce(true)
                .setOngoing(false)
                .setAutoCancel(false)
                .setSilent(true)
                .setContentIntent(openPi)
                .addAction(0, "STOP", stopPi)

            if (total > 0) {
                builder.setProgress(total, cleared.coerceIn(0, total), false)
            } else if (indeterminate) {
                builder.setProgress(0, 0, true)
            }
            return builder.build()
        }

        fun postLiveNotif(ctx: Context, text: String, cleared: Int, total: Int, indeterminate: Boolean) {
            try {
                val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.notify(NOTIF_ID, buildProgressNotification(ctx, text, cleared, total, indeterminate))
            } catch (_: Exception) {}
        }

        fun cancelAllNotifs(ctx: Context) {
            try {
                val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.cancelAll()
            } catch (_: Exception) {}
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var engine: BotEngine? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopEngineAndSelf(completed = false)
                return START_NOT_STICKY
            }
            ACTION_START, null -> {
                val cfg = BotConfig.load(this)
                startAsForeground("Connecting...", 0, 0, indeterminate = true)
                acquireWakeLock()

                engine?.stop(preserveCompletedState = false)
                engine = BotEngine(cfg).also { eng ->
                    eng.start(
                        scope = serviceScope,
                        onStatusUpdate = { statusText, cleared, total ->
                            BotLogBus.setStatus(statusText)
                            val indet = (total <= 0) && (
                                statusText.contains("Connecting") ||
                                    statusText.contains("Solving") ||
                                    statusText.contains("Planning")
                                )
                            postLiveNotif(this, statusText, cleared, total, indeterminate = indet)
                        },
                        onMatchAutoStop = { _ ->
                            // Auto-stop cleanly and remove ALL notifications — nothing left fixed!
                            stopEngineAndSelf(completed = true)
                        }
                    )
                }
                return START_NOT_STICKY
            }
        }
        return START_NOT_STICKY
    }

    private fun startAsForeground(statusText: String, cleared: Int, total: Int, indeterminate: Boolean) {
        val notif = buildProgressNotification(this, statusText, cleared, total, indeterminate)
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun acquireWakeLock() {
        releaseWakeLock()
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AlpacaPro::WakeLock").apply {
                setReferenceCounted(false)
                acquire(4L * 60L * 60L * 1000L)
            }
        } catch (_: Exception) {}
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {}
        wakeLock = null
    }

    private fun stopEngineAndSelf(completed: Boolean) {
        engine?.stop(preserveCompletedState = completed)
        engine = null
        releaseWakeLock()
        stopForeground(STOP_FOREGROUND_REMOVE)
        cancelAllNotifs(this)
        stopSelf()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // When user closes/swipes away the app: remove floating button, stop engine, and clear all notifications!
        FloatingControlOverlay.hide()
        stopEngineAndSelf(completed = false)
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        engine?.stop(preserveCompletedState = BotLogBus.progress.value.isCompleted)
        releaseWakeLock()
        cancelAllNotifs(this)
        serviceScope.cancel()
        super.onDestroy()
    }
}
