package com.alpaca.bot

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.View
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

object BotEngineController {
    private val fallbackScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var directEngine: BotEngine? = null
    @Volatile private var directWakeLock: PowerManager.WakeLock? = null
    @Volatile private var directWifiLock: WifiManager.WifiLock? = null

    fun anchorForWidget(ctx: Context) {
        val appCtx = ctx.applicationContext
        val i = Intent(appCtx, BotForegroundService::class.java).apply {
            action = BotForegroundService.ACTION_KEEP_WIDGET_ALIVE
        }
        try {
            ContextCompat.startForegroundService(appCtx, i)
        } catch (_: Exception) {}
    }

    fun resumeIfNeeded(ctx: Context): Boolean {
        val appCtx = ctx.applicationContext
        if (BotLogBus.running.value) return false
        val hasCp = MatchCheckpointPrefs.loadFresh(appCtx) != null
        val wasRunning = MatchCheckpointPrefs.wasEngineRunning(appCtx)
        if (!hasCp && !wasRunning) return false
        val i = Intent(appCtx, BotForegroundService::class.java).apply {
            action = BotForegroundService.ACTION_RESUME_OR_KEEP_ALIVE
        }
        return try {
            ContextCompat.startForegroundService(appCtx, i)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun onWidgetManuallyClosed(ctx: Context) {
        val appCtx = ctx.applicationContext
        WidgetPrefs.setPinned(appCtx, false)
        if (BotLogBus.running.value) {
            // Engine keeps running cleanly via top Notification HUD — NEVER interrupt an active match!
            val p = BotLogBus.progress.value
            BotForegroundService.postProNotif(appCtx, BotLogBus.status.value, p.clearedBlocks, p.totalBlocks, false)
            return
        }
        BotForegroundService.cancelWidgetReviveAlarm(appCtx)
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
        MatchCheckpointPrefs.clear(appCtx)
        stopDirectOnly(preserveCompleted = preserveCompleted)
        try {
            val stopIntent = Intent(appCtx, BotForegroundService::class.java).apply {
                action = BotForegroundService.ACTION_STOP
            }
            appCtx.startService(stopIntent)
        } catch (_: Exception) {
            if (!FloatingControlOverlay.isShowing && !WidgetPrefs.isPinned(appCtx)) {
                BotForegroundService.cancelAllNotifs(appCtx)
                try { appCtx.stopService(Intent(appCtx, BotForegroundService::class.java)) } catch (_: Exception) {}
            }
        }
    }

    private fun startDirectFallback(appCtx: Context) {
        val cfg = BotConfig.load(appCtx)
        acquireDirectLocks(appCtx)
        BotForegroundService.ensureChannel(appCtx)
        BotForegroundService.postProNotif(appCtx, "Connecting...", 0, 0, indeterminate = true)

        directEngine?.stop(preserveCompletedState = false)
        directEngine = BotEngine(cfg, appCtx).also { eng ->
            eng.start(
                scope = fallbackScope,
                onStatusUpdate = { statusText, cleared, total ->
                    BotLogBus.setStatus(statusText)
                    val indet = (total <= 0) && (statusText.contains("Connecting") || statusText.contains("Solving") || statusText.contains("Planning"))
                    BotForegroundService.postProNotif(appCtx, statusText, cleared, total, indeterminate = indet)
                },
                onMatchAutoStop = { summary ->
                    stopDirectOnly(preserveCompleted = true)
                    if (FloatingControlOverlay.isShowing || WidgetPrefs.isPinned(appCtx)) {
                        val p = BotLogBus.progress.value
                        BotForegroundService.postProNotif(appCtx, summary, p.clearedBlocks, p.totalBlocks, indeterminate = false)
                    } else {
                        BotForegroundService.cancelAllNotifs(appCtx)
                    }
                }
            )
        }
    }

    @Suppress("DEPRECATION")
    private fun acquireDirectLocks(appCtx: Context) {
        releaseDirectLocks()
        try {
            val pm = appCtx.getSystemService(Context.POWER_SERVICE) as PowerManager
            directWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AlpacaPro::DirectWakeLock").apply {
                setReferenceCounted(false)
                acquire(4L * 60L * 60L * 1000L)
            }
        } catch (_: Exception) {}
        try {
            val wm = appCtx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            directWifiLock = wm.createWifiLock(mode, "AlpacaPro::DirectWifiLock").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {}
    }

    private fun releaseDirectLocks() {
        try {
            if (directWakeLock?.isHeld == true) directWakeLock?.release()
        } catch (_: Exception) {}
        directWakeLock = null
        try {
            if (directWifiLock?.isHeld == true) directWifiLock?.release()
        } catch (_: Exception) {}
        directWifiLock = null
    }

    private fun stopDirectOnly(preserveCompleted: Boolean) {
        directEngine?.stop(preserveCompletedState = preserveCompleted)
        directEngine = null
        releaseDirectLocks()
    }
}

class BotForegroundService : Service() {

    companion object {
        const val ACTION_START = "com.alpaca.bot.ACTION_START"
        const val ACTION_STOP = "com.alpaca.bot.ACTION_STOP"
        const val ACTION_KEEP_WIDGET_ALIVE = "com.alpaca.bot.ACTION_KEEP_WIDGET_ALIVE"
        const val ACTION_RESUME_OR_KEEP_ALIVE = "com.alpaca.bot.ACTION_RESUME_OR_KEEP_ALIVE"
        const val ACTION_SHOW_WIDGET_FROM_NOTIF = "com.alpaca.bot.ACTION_SHOW_WIDGET_FROM_NOTIF"
        const val ACTION_CLOSE_WIDGET = "com.alpaca.bot.ACTION_CLOSE_WIDGET"
        const val CHANNEL_ID = "alpaca_pro_hud_v4"
        const val NOTIF_ID = 4501
        private const val REVIVE_REQ_CODE = 4599

        fun ensureChannel(ctx: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val ch = NotificationChannel(
                    CHANNEL_ID,
                    "Alpaca Pro Tactical HUD",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "High-contrast live progress HUD and zero-loss match backup"
                    setShowBadge(false)
                    lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                }
                val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.createNotificationChannel(ch)
            }
        }

        fun scheduleWidgetReviveAlarm(ctx: Context, delayMs: Long = 500L) {
            val needRevive = WidgetPrefs.isPinned(ctx) ||
                MatchCheckpointPrefs.loadFresh(ctx) != null ||
                MatchCheckpointPrefs.wasEngineRunning(ctx)
            if (!needRevive) return
            try {
                val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
                val intent = Intent(ctx, WidgetRestoreReceiver::class.java)
                val pi = PendingIntent.getBroadcast(
                    ctx,
                    REVIVE_REQ_CODE,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + delayMs, pi)
                } else {
                    am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + delayMs, pi)
                }
            } catch (_: Exception) {}
        }

        fun cancelWidgetReviveAlarm(ctx: Context) {
            try {
                val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
                val intent = Intent(ctx, WidgetRestoreReceiver::class.java)
                val pi = PendingIntent.getBroadcast(
                    ctx,
                    REVIVE_REQ_CODE,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                am.cancel(pi)
            } catch (_: Exception) {}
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
            val widgetOn = FloatingControlOverlay.isShowing || WidgetPrefs.isPinned(ctx)

            val modeLabel = if (cfg.isTrioMode) "TRIO 3P" else "SOLO 1P"
            val winsLabel = "${prog.sessionWins} WINS"

            val stageBadge = when {
                !isRunning && prog.stageBadge == "COMPLETE" -> "COMPLETE ✓"
                !isRunning && widgetOn -> "WIDGET LOCKED"
                prog.stageBadge == "STAGE 1" -> "STAGE 1"
                prog.stageBadge == "STAGE 2" -> "STAGE 2"
                prog.stageBadge == "FINISHING" -> "HOLD 45s"
                prog.stageBadge == "WAITING" -> "LISTENING"
                else -> "READY"
            }

            val badgeBgRes = when {
                stageBadge.startsWith("COMPLETE") -> R.drawable.bg_notif_pill_emerald
                stageBadge == "HOLD 45s" -> R.drawable.bg_notif_pill_amber
                stageBadge == "STAGE 1" || stageBadge == "STAGE 2" -> R.drawable.bg_notif_pill_indigo
                stageBadge == "LISTENING" || stageBadge == "WIDGET LOCKED" -> R.drawable.bg_notif_pill_cyan
                else -> R.drawable.bg_notif_pill_slate
            }

            val effTotal = if (total > 0) total else prog.totalBlocks
            val effCleared = if (total > 0) cleared.coerceIn(0, total) else prog.clearedBlocks
            val pct = when {
                effTotal > 0 -> ((effCleared * 100) / effTotal).coerceIn(0, 100)
                prog.stageBadge == "COMPLETE" -> 100
                else -> prog.percent.coerceIn(0, 100)
            }

            val hasPlanBadge = prog.planStatus.isNotEmpty() && effTotal > 0
            val planFull = prog.planStatus == "FULL"
            val compactPlanTxt = if (planFull) "FULL ✓" else "PARTIAL"
            val expPlanTxt = if (planFull) "FULL ${prog.plannedBlocks}/$effTotal ✓" else "PARTIAL ${prog.plannedBlocks}/$effTotal"
            val planBgRes = if (planFull) R.drawable.bg_notif_pill_emerald else R.drawable.bg_notif_pill_amber

            val compactTitle = when {
                effTotal > 0 -> "$effCleared/$effTotal blocks"
                !isRunning && widgetOn && prog.stageBadge != "COMPLETE" -> "Floating Widget Locked"
                statusLine.isNotBlank() -> statusLine
                else -> prog.headline
            }
            val compactMetric = if (indeterminate && effTotal <= 0) "LIVE" else "$pct%"

            val expHeadline = when {
                !isRunning && prog.stageBadge == "COMPLETE" -> prog.headline
                !isRunning && widgetOn -> "Floating Widget Locked On"
                effTotal > 0 -> "$effCleared / $effTotal Blocks Cleared"
                else -> prog.headline
            }
            val expDetail = when {
                !isRunning && widgetOn && prog.stageBadge != "COMPLETE" -> "Tap ▶ START anytime — auto-resumes even without widget"
                statusLine.isNotBlank() -> statusLine
                else -> prog.detail
            }

            val metricColor = when {
                pct >= 100 || stageBadge.startsWith("COMPLETE") -> Color.parseColor("#34D399")
                stageBadge == "HOLD 45s" -> Color.parseColor("#FBBF24")
                else -> Color.parseColor("#38BDF8")
            }

            val compactRv = RemoteViews(ctx.packageName, R.layout.notification_live_compact).apply {
                setTextViewText(R.id.ntStageBadge, stageBadge)
                setInt(R.id.ntStageBadge, "setBackgroundResource", badgeBgRes)
                if (hasPlanBadge) {
                    setViewVisibility(R.id.ntCompactPlanBadge, View.VISIBLE)
                    setTextViewText(R.id.ntCompactPlanBadge, compactPlanTxt)
                    setInt(R.id.ntCompactPlanBadge, "setBackgroundResource", planBgRes)
                } else {
                    setViewVisibility(R.id.ntCompactPlanBadge, View.GONE)
                }
                setTextViewText(R.id.ntCompactTitle, compactTitle)
                setTextViewText(R.id.ntCompactMetric, compactMetric)
                setTextColor(R.id.ntCompactMetric, metricColor)
                setProgressBar(R.id.ntCompactProgress, 100, pct, indeterminate && effTotal <= 0)
            }

            val expandedRv = RemoteViews(ctx.packageName, R.layout.notification_live_expanded).apply {
                setTextViewText(R.id.ntExpStageBadge, stageBadge)
                setInt(R.id.ntExpStageBadge, "setBackgroundResource", badgeBgRes)
                if (hasPlanBadge) {
                    setViewVisibility(R.id.ntExpPlanBadge, View.VISIBLE)
                    setTextViewText(R.id.ntExpPlanBadge, expPlanTxt)
                    setInt(R.id.ntExpPlanBadge, "setBackgroundResource", planBgRes)
                } else {
                    setViewVisibility(R.id.ntExpPlanBadge, View.GONE)
                }
                setTextViewText(R.id.ntExpModeBadge, modeLabel)
                setTextViewText(R.id.ntExpWinsBadge, winsLabel)
                setTextViewText(R.id.ntExpPercent, compactMetric)
                setTextColor(R.id.ntExpPercent, metricColor)
                setTextViewText(R.id.ntExpHeadline, expHeadline)
                setTextViewText(R.id.ntExpDetail, expDetail)
                setProgressBar(R.id.ntExpProgress, 100, pct, indeterminate && effTotal <= 0)

                val cWhite = Color.WHITE
                val cIdle = Color.parseColor("#94A3B8")
                fun applyStep(id: Int, bgRes: Int, txtColor: Int) {
                    setInt(id, "setBackgroundResource", bgRes)
                    setTextColor(id, txtColor)
                }

                when (prog.stageBadge) {
                    "STAGE 1" -> {
                        applyStep(R.id.ntStep1, R.drawable.bg_notif_step_active, cWhite)
                        applyStep(R.id.ntStep2, R.drawable.bg_notif_step_idle, cIdle)
                        applyStep(R.id.ntStep3, R.drawable.bg_notif_step_idle, cIdle)
                    }
                    "STAGE 2" -> {
                        applyStep(R.id.ntStep1, R.drawable.bg_notif_step_done, cWhite)
                        applyStep(R.id.ntStep2, R.drawable.bg_notif_step_active, cWhite)
                        applyStep(R.id.ntStep3, R.drawable.bg_notif_step_idle, cIdle)
                    }
                    "FINISHING" -> {
                        applyStep(R.id.ntStep1, R.drawable.bg_notif_step_done, cWhite)
                        applyStep(R.id.ntStep2, R.drawable.bg_notif_step_done, cWhite)
                        applyStep(R.id.ntStep3, R.drawable.bg_notif_step_hold, cWhite)
                    }
                    "COMPLETE" -> {
                        applyStep(R.id.ntStep1, R.drawable.bg_notif_step_done, cWhite)
                        applyStep(R.id.ntStep2, R.drawable.bg_notif_step_done, cWhite)
                        applyStep(R.id.ntStep3, R.drawable.bg_notif_step_done, cWhite)
                    }
                    else -> {
                        applyStep(R.id.ntStep1, R.drawable.bg_notif_step_idle, cIdle)
                        applyStep(R.id.ntStep2, R.drawable.bg_notif_step_idle, cIdle)
                        applyStep(R.id.ntStep3, R.drawable.bg_notif_step_idle, cIdle)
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
                .setColor(Color.parseColor("#00D4FF"))
                .setColorized(true)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
                .setStyle(NotificationCompat.DecoratedCustomViewStyle())
                .setCustomContentView(compactRv)
                .setCustomBigContentView(expandedRv)
                .setContentTitle("Alpaca Pro")
                .setContentText(compactTitle)
                .setOnlyAlertOnce(true)
                .setOngoing(true)
                .setSilent(true)
                .setContentIntent(openPi)
                .apply {
                    if (widgetOn || isRunning) {
                        val repostIntent = Intent(ctx, BotForegroundService::class.java).apply { action = ACTION_KEEP_WIDGET_ALIVE }
                        val repostPi = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                            PendingIntent.getForegroundService(ctx, 4, repostIntent, piFlags)
                        } else {
                            PendingIntent.getService(ctx, 4, repostIntent, piFlags)
                        }
                        setDeleteIntent(repostPi)
                    }
                }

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
            } else if (isRunning && FloatingControlOverlay.canDraw(ctx)) {
                val showWidgetIntent = Intent(ctx, BotForegroundService::class.java).apply { action = ACTION_SHOW_WIDGET_FROM_NOTIF }
                val showWidgetPi = PendingIntent.getService(ctx, 5, showWidgetIntent, piFlags)
                builder.addAction(0, "◎ SHOW WIDGET", showWidgetPi)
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
    private val mainHandler = Handler(Looper.getMainLooper())
    private var engine: BotEngine? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var widgetWatchdogJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel(this)
        ensurePinnedWidgetVisible()
        startWidgetWatchdog()
    }

    private fun ensurePinnedWidgetVisible() {
        if (WidgetPrefs.isPinned(this) && FloatingControlOverlay.canDraw(this)) {
            mainHandler.post {
                if (WidgetPrefs.isPinned(this@BotForegroundService) && !FloatingControlOverlay.isAttached()) {
                    FloatingControlOverlay.show(this@BotForegroundService, fromRestore = true)
                }
            }
        }
    }

    private fun startWidgetWatchdog() {
        widgetWatchdogJob?.cancel()
        widgetWatchdogJob = serviceScope.launch {
            while (isActive) {
                delay(15_000L)
                if (WidgetPrefs.isPinned(this@BotForegroundService)) {
                    ensurePinnedWidgetVisible()
                }
            }
        }
    }

    private fun launchEngine(resumeCp: MatchCheckpoint? = null): Int {
        val cfg = BotConfig.load(this)
        if (cfg.leaderUid <= 0L || cfg.leaderSecret.isBlank()) {
            if (!WidgetPrefs.isPinned(this) && !FloatingControlOverlay.isShowing) {
                stopEngineAndSelf(completed = false)
                return START_NOT_STICKY
            }
            startAsForeground("Enter UID & Secret first", 0, 0, indeterminate = false)
            return START_STICKY
        }

        val initLine = if (resumeCp != null) "Resuming match..." else "Connecting..."
        startAsForeground(initLine, resumeCp?.uiCleared ?: 0, resumeCp?.uiTotal ?: 0, indeterminate = resumeCp == null)
        acquireLocks()

        engine?.stop(preserveCompletedState = false)
        engine = BotEngine(cfg, applicationContext).also { eng ->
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
                    engine?.stop(preserveCompletedState = true)
                    engine = null
                    releaseLocks()
                    if (WidgetPrefs.isPinned(this) || FloatingControlOverlay.isShowing) {
                        ensurePinnedWidgetVisible()
                        val p = BotLogBus.progress.value
                        postProNotif(this, summaryText, p.clearedBlocks, p.totalBlocks, indeterminate = false)
                    } else {
                        stopEngineAndSelf(completed = true)
                    }
                },
                resumeCheckpoint = resumeCp
            )
        }
        return START_STICKY
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // CRITICAL: On ANY unexpected OS kill / START_STICKY restart (intent == null) OR WidgetRestoreReceiver revival:
        // 1. Restore pinned floating widget immediately so Android 15 keeps SYSTEM_ALERT_WINDOW FGS privilege active.
        // 2. If a fresh mid-match checkpoint exists (Stage 1 / Stage 2 Solve / Stage 2 Clear / 45s Hold) -> AUTO-RESUME exact state!
        // 3. Else if engine was actively running/listening (Waiting / Trio) -> AUTO-RECONNECT immediately (never fall back to idle 0%)!
        if (intent == null || intent.action == ACTION_RESUME_OR_KEEP_ALIVE) {
            ensurePinnedWidgetVisible()
            if (BotLogBus.running.value) {
                val p = BotLogBus.progress.value
                startAsForeground(BotLogBus.status.value, p.clearedBlocks, p.totalBlocks, indeterminate = false)
                return START_STICKY
            }
            val cp = MatchCheckpointPrefs.loadFresh(this)
            if (cp != null) {
                return launchEngine(resumeCp = cp)
            }
            if (MatchCheckpointPrefs.wasEngineRunning(this)) {
                BotLogBus.log("Auto-Reconnected after restart ✓")
                return launchEngine(resumeCp = null)
            }
            if (WidgetPrefs.isPinned(this)) {
                startAsForeground("Floating widget active", 0, 0, indeterminate = false)
                return START_STICKY
            }
            stopEngineAndSelf(completed = false)
            return START_NOT_STICKY
        }

        when (intent.action) {
            ACTION_KEEP_WIDGET_ALIVE -> {
                ensurePinnedWidgetVisible()
                val cp = if (!BotLogBus.running.value) MatchCheckpointPrefs.loadFresh(this) else null
                if (cp != null) {
                    return launchEngine(resumeCp = cp)
                }
                if (!BotLogBus.running.value && MatchCheckpointPrefs.wasEngineRunning(this)) {
                    BotLogBus.log("Auto-Reconnected after background restart ✓")
                    return launchEngine(resumeCp = null)
                }
                if (!BotLogBus.running.value) {
                    startAsForeground("Floating widget active", 0, 0, indeterminate = false)
                } else {
                    val p = BotLogBus.progress.value
                    startAsForeground(BotLogBus.status.value, p.clearedBlocks, p.totalBlocks, indeterminate = false)
                }
                return START_STICKY
            }
            ACTION_SHOW_WIDGET_FROM_NOTIF -> {
                if (FloatingControlOverlay.canDraw(this)) {
                    WidgetPrefs.setPinned(this, true)
                    ensurePinnedWidgetVisible()
                }
                val p = BotLogBus.progress.value
                startAsForeground(BotLogBus.status.value, p.clearedBlocks, p.totalBlocks, indeterminate = false)
                return START_STICKY
            }
            ACTION_CLOSE_WIDGET -> {
                WidgetPrefs.setPinned(this, false)
                mainHandler.post { FloatingControlOverlay.hideInternalOnly() }
                if (!BotLogBus.running.value) {
                    cancelWidgetReviveAlarm(this)
                    stopEngineAndSelf(completed = BotLogBus.progress.value.isCompleted)
                    return START_NOT_STICKY
                } else {
                    val p = BotLogBus.progress.value
                    startAsForeground(BotLogBus.status.value, p.clearedBlocks, p.totalBlocks, indeterminate = false)
                    return START_STICKY
                }
            }
            ACTION_STOP -> {
                MatchCheckpointPrefs.clear(this)
                engine?.stop(preserveCompletedState = false)
                engine = null
                releaseLocks()
                if (WidgetPrefs.isPinned(this) || FloatingControlOverlay.isShowing) {
                    ensurePinnedWidgetVisible()
                    startAsForeground("Standby — tap ▶ START when ready", 0, 0, indeterminate = false)
                    return START_STICKY
                } else {
                    stopEngineAndSelf(completed = false)
                    return START_NOT_STICKY
                }
            }
            ACTION_START -> {
                MatchCheckpointPrefs.clearMatchOnly(this)
                MatchCheckpointPrefs.markEngineRunning(this, true)
                return launchEngine(resumeCp = null)
            }
        }
        return START_STICKY
    }

    private fun startAsForeground(statusText: String, cleared: Int, total: Int, indeterminate: Boolean) {
        val notif = buildProNotification(this, statusText, cleared, total, indeterminate)
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIF_ID, notif)
            }
        } catch (_: Exception) {
            // Android 14/15 background FGS restriction fallback: keep notification alive without crashing!
            postProNotif(this, statusText, cleared, total, indeterminate)
        }
    }

    @Suppress("DEPRECATION")
    private fun acquireLocks() {
        releaseLocks()
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AlpacaPro::WakeLock").apply {
                setReferenceCounted(false)
                acquire(4L * 60L * 60L * 1000L)
            }
        } catch (_: Exception) {}
        try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wm.createWifiLock(mode, "AlpacaPro::WifiLock").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {}
    }

    private fun releaseLocks() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {}
        wakeLock = null
        try {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        } catch (_: Exception) {}
        wifiLock = null
    }

    private fun stopEngineAndSelf(completed: Boolean) {
        widgetWatchdogJob?.cancel()
        engine?.stop(preserveCompletedState = completed)
        engine = null
        releaseLocks()
        try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Exception) {}
        cancelAllNotifs(this)
        stopSelf()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (WidgetPrefs.isPinned(this) ||
            BotLogBus.running.value ||
            MatchCheckpointPrefs.loadFresh(this) != null ||
            MatchCheckpointPrefs.wasEngineRunning(this)
        ) {
            scheduleWidgetReviveAlarm(this, delayMs = 400L)
        } else {
            stopEngineAndSelf(completed = false)
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        widgetWatchdogJob?.cancel()
        val hasCheckpoint = MatchCheckpointPrefs.loadFresh(this) != null
        val wasRunning = MatchCheckpointPrefs.wasEngineRunning(this)
        // Do NOT clear checkpoint/running state on unexpected OS kill — let revival auto-resume cleanly!
        releaseLocks()
        if (WidgetPrefs.isPinned(this) || hasCheckpoint || wasRunning) {
            scheduleWidgetReviveAlarm(this, delayMs = 450L)
        } else {
            engine?.stop(preserveCompletedState = BotLogBus.progress.value.isCompleted)
            cancelAllNotifs(this)
        }
        serviceScope.cancel()
        super.onDestroy()
    }
}
