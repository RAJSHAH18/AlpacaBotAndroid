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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

class BotForegroundService : Service() {

    companion object {
        const val ACTION_START = "com.alpaca.bot.ACTION_START"
        const val ACTION_STOP = "com.alpaca.bot.ACTION_STOP"
        private const val CHANNEL_ID = "alpaca_pro_channel"
        private const val NOTIF_ID = 4501
        private const val COMPLETE_NOTIF_ID = 4502
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var engine: BotEngine? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopEngineAndSelf(completed = false, summaryText = null)
                return START_NOT_STICKY
            }
            ACTION_START, null -> {
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.cancel(COMPLETE_NOTIF_ID)

                val cfg = BotConfig.load(this)
                startAsForeground("Connecting...", 0, 0)
                acquireWakeLock()

                engine?.stop(preserveCompletedState = false)
                engine = BotEngine(cfg).also { eng ->
                    eng.start(
                        scope = serviceScope,
                        onStatusUpdate = { statusText, cleared, total ->
                            BotLogBus.setStatus(statusText)
                            updateLiveNotification(statusText, cleared, total)
                        },
                        onMatchAutoStop = { summaryText ->
                            stopEngineAndSelf(completed = true, summaryText = summaryText)
                        }
                    )
                }
                return START_STICKY
            }
        }
        return START_NOT_STICKY
    }

    private fun startAsForeground(statusText: String, cleared: Int, total: Int) {
        val notif = buildLiveNotification(statusText, cleared, total)
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "Alpaca Pro Assistant",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Live match progress and auto-stop status"
            }
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildLiveNotification(text: String, cleared: Int, total: Int): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val openPi = PendingIntent.getActivity(this, 0, openIntent, piFlags)

        val stopIntent = Intent(this, BotForegroundService::class.java).apply { action = ACTION_STOP }
        val stopPi = PendingIntent.getService(this, 1, stopIntent, piFlags)

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_bot_notif)
            .setContentTitle("Alpaca Pro")
            .setContentText(text)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setContentIntent(openPi)
            .addAction(0, "STOP", stopPi)

        if (total > 0) {
            builder.setProgress(total, cleared.coerceIn(0, total), false)
        }
        return builder.build()
    }

    private fun updateLiveNotification(text: String, cleared: Int, total: Int) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildLiveNotification(text, cleared, total))
    }

    private fun postCompletionNotification(summaryText: String) {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val openPi = PendingIntent.getActivity(this, 2, openIntent, piFlags)

        val nextIntent = Intent(this, BotForegroundService::class.java).apply { action = ACTION_START }
        val nextPi = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            PendingIntent.getForegroundService(this, 3, nextIntent, piFlags)
        } else {
            PendingIntent.getService(this, 3, nextIntent, piFlags)
        }

        val notif = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_bot_notif)
            .setContentTitle("Alpaca Pro • Match Complete ✓")
            .setContentText(summaryText)
            .setAutoCancel(true)
            .setOngoing(false)
            .setContentIntent(openPi)
            .addAction(0, "START NEXT", nextPi)
            .build()

        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(COMPLETE_NOTIF_ID, notif)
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

    private fun stopEngineAndSelf(completed: Boolean, summaryText: String?) {
        engine?.stop(preserveCompletedState = completed)
        engine = null
        releaseWakeLock()
        stopForeground(STOP_FOREGROUND_REMOVE)
        if (completed && !summaryText.isNullOrBlank()) {
            postCompletionNotification(summaryText)
        }
        stopSelf()
    }

    override fun onDestroy() {
        engine?.stop(preserveCompletedState = BotLogBus.progress.value.isCompleted)
        releaseWakeLock()
        serviceScope.cancel()
        super.onDestroy()
    }
}
