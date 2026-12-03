package com.alpaca.bot

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.widget.RemoteViews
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

    fun anchorForWidget(ctx: Context) {
        val appCtx = ctx.applicationContext
        val i = Intent(appCtx, BotForegroundService::class.java).apply {
            action = BotForegroundService.ACTION_KEEP_WIDGET_ALIVE
        }
        try {
            ContextCompat.startForegroundService(appCtx, i)
        } catch (_: Exception) {}
    }

    fun onWidgetManuallyClosed(ctx: Context) {
        val appCtx = ctx.applicationContext
        if (BotLogBus.running.value) return
        stopDirectOnly(preserveCompleted = BotLogBus.progress.value.isCompleted)
        try {
            val i = Intent(appCtx, BotForegroundService::class.java).apply {
                action = BotForegroundService.ACTION_CLOSE_WIDGET
            }
            appCtx.startService(i)
        } catch (_: Exception) {
            BotForegroundService.cancelAllNotifs(appCtx)
        }
    }

    fun start(ctx: Context) {
        val appCtx = ctx.applicationContext
        stopDirectOnly(preserveCompleted = false)
        val startIntent = Intent(appCtx, BotForegroundService::class.java).apply {
            action = BotForegroundService.ACTION_START
        }
        try {
            ContextCompat.startForegroundService(appCtx, startIntent)
        } catch (_: Exception) {
            startDirectFallback(appCtx)
        }
    }

    fun stop(ctx: Context, preserveCompleted: Boolean = false) {
        val appCtx = ctx.applicationContext
        stopDirectOnly(preserveCompleted = preserveCompleted)
        try {
            val stopIntent = Intent(appCtx, BotForegroundService::class.java).apply {
                action = BotForegroundService.ACTION_STOP
            }
            appCtx.startService(stopIntent)
        } catch (_: Exception) {
            if (!FloatingControlOverlay.isShowing) {
                BotForegroundService.cancelAllNotifs(appCtx)
                try { appCtx.stopService(Intent(appCtx, BotForegroundService::class.java)) } catch (_: Exception) {}
            }
        }
    }

    private fun startDirectFallback(appCtx: Context) {
        val cfg = BotConfig.load(appCtx)
        acquireDirectWakeLock(appCtx)
        BotForegroundService.ensureChannel(appCtx)
        BotForegroundService.postProNotif(appCtx, "Connecting...", 0, 0, indeterminate = true)

        directEngine?.stop(preserveCompletedState = false)
        directEngine = BotEngine(cfg).also { eng ->
            eng.start(
                scope = fallbackScope,
                onStatusUpdate = { statusText, cleared, total ->
                    BotLogBus.setStatus(statusText)
                    val indet = (total <= 0) && (statusText.contains("Connecting") || statusText.contains("Solving") || statusText.contains("Planning"))
                    BotForegroundService.postProNotif(appCtx, statusText, cleared, total, indeterminate = indet)
                },
                onMatchAutoStop = { summary ->
                    stopDirectOnly(preserveCompleted = true)
                    if (FloatingControlOverlay.isShowing) {
                        BotForegroundService.postProNotif(appCtx, summary, 100, 100, indeterminate = false)
                    } else {
                        BotForegroundService.cancelAllNotifs(appCtx)
                    }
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
        const val ACTION_KEEP_WIDGET_ALIVE = "com.alpaca.bot.ACTION_KEEP_WIDGET_ALIVE"
        const val ACTION_CLOSE_WIDGET = "com.alpaca.bot.ACTION_CLOSE_WIDGET"
        const val CHANNEL_ID = "alpaca_pro_channel_v3"
        const val NOTIF_ID = 4501

        fun ensureChannel(ctx: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val ch = NotificationChannel(
                    CHANNEL_ID,
                    "Alpaca Pro Live HUD",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Rich live progress HUD while playing or floating widget is open"
                    setShowBadge(false)
                }
                val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.createNotificationChannel(ch)
            }
        }

        fun buildProNotification(
            ctx: Context,
            statusLine: String,
            cleared: Int,
            total: Int,
            indeterminate: Boolean
        ): Notification {
            val cfg = BotConfig.load(ctx)
            val prog = BotLogBus.progress.value
            val isRunning = BotLogBus.running.value
            val widgetOn = FloatingControlOverlay.isShowing

            val modeLabel = if (cfg.isTrioMode) "TRIO 3P" else "SOLO 1P"
            val stageBadge = when {
                !isRunning && prog.stageBadge == "COMPLETE" -> "COMPLETE ✓"
                !isRunning && widgetOn -> "WIDGET READY"
                prog.stageBadge == "STAGE 1" -> "STAGE 1"
                prog.stageBadge == "STAGE 2" -> "STAGE 2"
                prog.stageBadge == "FINISHING" -> "HOLD 45s"
                prog.stageBadge == "WAITING" -> "WAITING"
                else -> "READY"
            }

            val badgeColor = when {
                stageBadge.startsWith("COMPLETE") -> Color.parseColor("#10B981")
                stageBadge == "HOLD 45s" -> Color.parseColor("#F59E0B")
                stageBadge == "STAGE 1" || stageBadge == "STAGE 2" -> Color.parseColor("#818CF8")
                stageBadge == "WAITING" -> Color.parseColor("#38BDF8")
                else -> Color.parseColor("#94A3B8")
            }

            val effTotal = if (total > 0) total else prog.totalBlocks
            val effCleared = if (total > 0) cleared.coerceIn(0, total) else prog.clearedBlocks
            val pct = when {
                effTotal > 0 -> ((effCleared * 100) / effTotal).coerceIn(0, 100)
                prog.stageBadge == "COMPLETE" -> 100
                else -> prog.percent.coerceIn(0, 100)
            }

            val compactTitle = when {
                effTotal > 0 -> "${prog.headline} • $effCleared/$effTotal"
                statusLine.isNotBlank() -> statusLine
                else -> prog.headline
            }
            val compactMetric = if (indeterminate && effTotal <= 0) "•••" else "$pct%"

            val expHeadline = when {
                !isRunning && prog.stageBadge == "COMPLETE" -> prog.headline
                !isRunning && widgetOn -> "Floating Widget Active"
                effTotal > 0 -> "$effCleared / $effTotal Blocks"
                else -> prog.headline
            }
            val expDetail = when {
                !isRunning && widgetOn && prog.stageBadge != "COMPLETE" -> "Tap Start here or on the widget — stays open until ✕"
                statusLine.isNotBlank() -> statusLine
                else -> prog.detail
            }

            // Build Compact RemoteViews
            val compactRv = RemoteViews(ctx.packageName, R.layout.notification_live_compact).apply {
                setTextViewText(R.id.ntStageBadge, stageBadge)
                setTextColor(R.id.ntStageBadge, badgeColor)
                setTextViewText(R.id.ntCompactTitle, compactTitle)
                setTextViewText(R.id.ntCompactMetric, compactMetric)
                setTextColor(R.id.ntCompactMetric, if (pct >= 100) Color.parseColor("#10B981") else Color.parseColor("#38BDF8"))
                setProgressBar(R.id.ntCompactProgress, 100, pct, indeterminate && effTotal <= 0)
            }

            // Build Expanded RemoteViews
            val expandedRv = RemoteViews(ctx.packageName, R.layout.notification_live_expanded).apply {
                setTextViewText(R.id.ntExpStageBadge, stageBadge)
                setTextColor(R.id.ntExpStageBadge, badgeColor)
                setTextViewText(R.id.ntExpModeBadge, modeLabel)
                setTextViewText(R.id.ntExpPercent, compactMetric)
                setTextColor(R.id.ntExpPercent, if (pct >= 100) Color.parseColor("#10B981") else Color.parseColor("#38BDF8"))
                setTextViewText(R.id.ntExpHeadline, expHeadline)
                setTextViewText(R.id.ntExpDetail, expDetail)
                setProgressBar(R.id.ntExpProgress, 100, pct, indeterminate && effTotal <= 0)

                val cDone = Color.parseColor("#10B981")
                val cActive = Color.parseColor("#818CF8")
                val cIdle = Color.parseColor("#64748B")
                when (prog.stageBadge) {
                    "STAGE 1" -> {
                        setTextColor(R.id.ntStep1, cActive)
                        setTextColor(R.id.ntStep2, cIdle)
                        setTextColor(R.id.ntStep3, cIdle)
                    }
                    "STAGE 2" -> {
                        setTextColor(R.id.ntStep1, cDone)
                        setTextColor(R.id.ntStep2, cActive)
                        setTextColor(R.id.ntStep3, cIdle)
                    }
                    "FINISHING" -> {
                        setTextColor(R.id.ntStep1, cDone)
                        setTextColor(R.id.ntStep2, cDone)
                        setTextColor(R.id.ntStep3, Color.parseColor("#F59E0B"))
                    }
                    "COMPLETE" -> {
                        setTextColor(R.id.ntStep1, cDone)
                        setTextColor(R.id.ntStep2, cDone)
                        setTextColor(R.id.ntStep3, cDone)
                    }
                    else -> {
                        setTextColor(R.id.ntStep1, cIdle)
                        setTextColor(R.id.ntStep2, cIdle)
                        setTextColor(R.id.ntStep3, cIdle)
                    }
                }
            }

            val openIntent = Intent(ctx, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            val openPi = PendingIntent.getActivity(ctx, 0, openIntent, piFlags)

            val builder = NotificationCompat.Builder(ctx, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_bot_notif)
                .setColor(Color.parseColor("#6366F1"))
                .setStyle(NotificationCompat.DecoratedCustomViewStyle())
                .setCustomContentView(compactRv)
                .setCustomBigContentView(expandedRv)
                .setContentTitle("Alpaca Pro")
                .setContentText(compactTitle)
                .setOnlyAlertOnce(true)
                .setOngoing(false)
                .setSilent(true)
                .setContentIntent(openPi)

            if (isRunning) {
                val stopIntent = Intent(ctx, BotForegroundService::class.java).apply { action = ACTION_STOP }
                val stopPi = PendingIntent.getService(ctx, 1, stopIntent, piFlags)
                builder.addAction(0, "■ STOP", stopPi)
            } else {
                val startIntent = Intent(ctx, BotForegroundService::class.java).apply { action = ACTION_START }
                val startPi = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    PendingIntent.getForegroundService(ctx, 2, startIntent, piFlags)
                } else {
                    PendingIntent.getService(ctx, 2, startIntent, piFlags)
                }
                builder.addAction(0, "▶ START", startPi)
            }

            if (widgetOn) {
                val closeWidgetIntent = Intent(ctx, BotForegroundService::class.java).apply { action = ACTION_CLOSE_WIDGET }
                val closeWidgetPi = PendingIntent.getService(ctx, 3, closeWidgetIntent, piFlags)
                builder.addAction(0, "✕ CLOSE WIDGET", closeWidgetPi)
            }

            return builder.build()
        }

        fun postProNotif(ctx: Context, statusLine: String, cleared: Int, total: Int, indeterminate: Boolean) {
            try {
                val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.notify(NOTIF_ID, buildProNotification(ctx, statusLine, cleared, total, indeterminate))
            } catch (_: Exception) {}
        }

        fun cancelAllNotifs(ctx: Context) {
            try {
                val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.cancel(NOTIF_ID)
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
            ACTION_KEEP_WIDGET_ALIVE -> {
                if (!BotLogBus.running.value) {
                    startAsForeground("Floating widget active", 0, 0, indeterminate = false)
                } else {
                    postProNotif(this, BotLogBus.status.value, BotLogBus.progress.value.clearedBlocks, BotLogBus.progress.value.totalBlocks, false)
                }
                return START_STICKY
            }
            ACTION_CLOSE_WIDGET -> {
                FloatingControlOverlay.hideInternalOnly()
                if (!BotLogBus.running.value) {
                    stopEngineAndSelf(completed = BotLogBus.progress.value.isCompleted)
                    return START_NOT_STICKY
                } else {
                    // Engine still running without widget: refresh notification to remove CLOSE WIDGET button
                    val p = BotLogBus.progress.value
                    postProNotif(this, BotLogBus.status.value, p.clearedBlocks, p.totalBlocks, false)
                    return START_STICKY
                }
            }
            ACTION_STOP -> {
                engine?.stop(preserveCompletedState = false)
                engine = null
                releaseWakeLock()
                if (FloatingControlOverlay.isShowing) {
                    // Keep lightweight foreground anchor alive so floating widget NEVER gets killed until manual ✕!
                    startAsForeground("Standby — tap Start when ready", 0, 0, indeterminate = false)
                    return START_STICKY
                } else {
                    stopEngineAndSelf(completed = false)
                    return START_NOT_STICKY
                }
            }
            ACTION_START, null -> {
                val cfg = BotConfig.load(this)
                if (cfg.leaderUid <= 0L || cfg.leaderSecret.isBlank()) {
                    if (!FloatingControlOverlay.isShowing) {
                        stopEngineAndSelf(completed = false)
                        return START_NOT_STICKY
                    }
                    startAsForeground("Enter UID & Secret first", 0, 0, indeterminate = false)
                    return START_STICKY
                }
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
                            postProNotif(this, statusText, cleared, total, indeterminate = indet)
                        },
                        onMatchAutoStop = { summaryText ->
                            // Engine stops cleanly & releases WakeLock.
                            // If Floating Widget is open -> keep lightweight standby anchor so widget stays until manual ✕!
                            engine?.stop(preserveCompletedState = true)
                            engine = null
                            releaseWakeLock()
                            if (FloatingControlOverlay.isShowing) {
                                val p = BotLogBus.progress.value
                                postProNotif(this, summaryText, p.clearedBlocks, p.totalBlocks, indeterminate = false)
                            } else {
                                stopEngineAndSelf(completed = true)
                            }
                        }
                    )
                }
                return START_STICKY
            }
        }
        return START_NOT_STICKY
    }

    private fun startAsForeground(statusText: String, cleared: Int, total: Int, indeterminate: Boolean) {
        val notif = buildProNotification(this, statusText, cleared, total, indeterminate)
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
        // NEVER kill the floating widget or an active match when the user swipes/closes the main app!
        if (!FloatingControlOverlay.isShowing && !BotLogBus.running.value) {
            stopEngineAndSelf(completed = false)
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        engine?.stop(preserveCompletedState = BotLogBus.progress.value.isCompleted)
        releaseWakeLock()
        if (!FloatingControlOverlay.isShowing) {
            cancelAllNotifs(this)
        }
        serviceScope.cancel()
        super.onDestroy()
    }
}
