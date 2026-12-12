package com.alpaca.bot

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlin.math.abs

object FloatingControlOverlay {
    private var wm: WindowManager? = null
    private var rootView: LinearLayout? = null
    private var dotView: View? = null
    private var tvStageTitle: TextView? = null
    private var tvModePill: TextView? = null
    private var btnCollapse: TextView? = null
    private var btnClose: TextView? = null
    private var progressPanel: LinearLayout? = null
    private var tvPlanBadge: TextView? = null
    private var tvBlocks: TextView? = null
    private var miniProgress: ProgressBar? = null
    private var btnToggle: TextView? = null
    private var obsJob: Job? = null
    private var isCollapsed: Boolean = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private val _visibleFlow = MutableStateFlow(false)
    val visibleFlow: StateFlow<Boolean> = _visibleFlow

    val isShowing: Boolean get() = rootView != null

    fun isAttached(): Boolean {
        val v = rootView ?: return false
        return v.isAttachedToWindow
    }

    fun canDraw(ctx: Context): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(ctx)
    }

    fun show(ctx: Context, fromRestore: Boolean = false) {
        val appCtx = ctx.applicationContext
        if (rootView != null) {
            if (isAttached()) {
                WidgetPrefs.setPinned(appCtx, true)
                if (!fromRestore) BotEngineController.anchorForWidget(appCtx)
                return
            } else {
                hideInternalOnly()
            }
        }
        if (!canDraw(appCtx)) return

        val overlayCtx: Context = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                val dm = appCtx.getSystemService(Context.DISPLAY_SERVICE) as android.hardware.display.DisplayManager
                val defaultDisplay = dm.getDisplay(android.view.Display.DEFAULT_DISPLAY)
                if (defaultDisplay != null) {
                    appCtx.createDisplayContext(defaultDisplay)
                        .createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null)
                } else {
                    appCtx
                }
            } catch (_: Exception) {
                appCtx
            }
        } else {
            appCtx
        }
        val windowManager = overlayCtx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        wm = windowManager

        val metrics = appCtx.resources.displayMetrics
        val dp = metrics.density
        fun Int.dp(): Int = (this * dp).toInt()
        val touchSlop = ViewConfiguration.get(appCtx).scaledTouchSlop.coerceAtLeast(10.dp())
        val cfg = BotConfig.load(appCtx)

        val container = LinearLayout(appCtx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(12.dp(), 10.dp(), 12.dp(), 10.dp())
            minimumWidth = 184.dp()
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#F5070D1B"))
                cornerRadius = 20.dp().toFloat()
                setStroke(2.dp(), Color.parseColor("#BB6366F1"))
            }
            elevation = 16.dp().toFloat()
        }

        // Auto-reattach if OS/fullscreen game unexpectedly detaches overlay while pinned (never stops BotEngine!)
        container.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {}
            override fun onViewDetachedFromWindow(v: View) {
                if (rootView === v && WidgetPrefs.isPinned(appCtx)) {
                    rootView = null
                    _visibleFlow.value = false
                    mainHandler.postDelayed({
                        if (WidgetPrefs.isPinned(appCtx) && !isAttached() && canDraw(appCtx)) {
                            show(appCtx, fromRestore = true)
                        }
                    }, 350L)
                }
            }
        })

        // Top Header Row: live pulse dot + stage label + mode pill + minimize (–) + manual close (✕)
        val headerRow = LinearLayout(appCtx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val dot = View(appCtx).apply {
            layoutParams = LinearLayout.LayoutParams(9.dp(), 9.dp()).apply {
                marginEnd = 6.dp()
            }
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#38BDF8"))
            }
        }

        val stageTitle = TextView(appCtx).apply {
            text = "Ready"
            textSize = 12f
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            maxLines = 1
        }

        val modePill = TextView(appCtx).apply {
            text = if (cfg.isTrioMode) "3P" else "1P"
            textSize = 9.5f
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(6.dp(), 2.dp(), 6.dp(), 2.dp())
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0284C7"))
                cornerRadius = 8.dp().toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = 4.dp()
            }
        }

        val collapseBtn = TextView(appCtx).apply {
            text = "–"
            textSize = 13f
            setTextColor(Color.parseColor("#E2E8F0"))
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#263554"))
                cornerRadius = 8.dp().toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(24.dp(), 24.dp()).apply {
                marginStart = 5.dp()
            }
        }

        val closeBtn = TextView(appCtx).apply {
            text = "✕"
            textSize = 11f
            setTextColor(Color.parseColor("#FDA4AF"))
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#44F43F5E"))
                cornerRadius = 8.dp().toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(24.dp(), 24.dp()).apply {
                marginStart = 5.dp()
            }
        }

        headerRow.addView(dot)
        headerRow.addView(stageTitle)
        headerRow.addView(modePill)
        headerRow.addView(collapseBtn)
        headerRow.addView(closeBtn)

        val progPanel = LinearLayout(appCtx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 7.dp(), 0, 7.dp())
        }

        // Prominent FULL / PARTIAL Plan Badge right on the floating widget!
        val planBadge = TextView(appCtx).apply {
            text = ""
            textSize = 10.5f
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(8.dp(), 3.dp(), 8.dp(), 3.dp())
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#059669"))
                cornerRadius = 8.dp().toFloat()
            }
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = 5.dp()
            }
        }

        val blocksTxt = TextView(appCtx).apply {
            text = "Tap Start to play"
            textSize = 11.5f
            setTextColor(Color.parseColor("#E2E8F0"))
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
        }

        val bar = ProgressBar(appCtx, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            progressDrawable = ContextCompat.getDrawable(appCtx, R.drawable.progress_notif_strong)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                7.dp()
            ).apply {
                topMargin = 5.dp()
            }
        }

        progPanel.addView(planBadge)
        progPanel.addView(blocksTxt)
        progPanel.addView(bar)

        val toggleBtn = TextView(appCtx).apply {
            text = if (BotLogBus.running.value) "■  STOP" else "▶  START"
            textSize = 13f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(12.dp(), 9.dp(), 12.dp(), 9.dp())
            typeface = Typeface.DEFAULT_BOLD
            background = GradientDrawable().apply {
                setColor(if (BotLogBus.running.value) Color.parseColor("#E11D48") else Color.parseColor("#059669"))
                cornerRadius = 12.dp().toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = 2.dp()
            }
        }

        container.addView(headerRow)
        container.addView(progPanel)
        container.addView(toggleBtn)

        val typeFlag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val (savedX, savedY) = WidgetPrefs.loadPosition(appCtx, 18.dp(), 160.dp())
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            typeFlag,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = savedX.coerceIn(0, (metrics.widthPixels - 120.dp()).coerceAtLeast(0))
            y = savedY.coerceIn(0, (metrics.heightPixels - 120.dp()).coerceAtLeast(0))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        var initX = 0
        var initY = 0
        var touchX = 0f
        var touchY = 0f
        var dragging = false

        fun makeInteractiveTouch(pressFeedbackView: View?, onTap: (() -> Unit)?): View.OnTouchListener {
            return View.OnTouchListener { _, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        initX = params.x
                        initY = params.y
                        touchX = event.rawX
                        touchY = event.rawY
                        dragging = false
                        pressFeedbackView?.alpha = 0.72f
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = (event.rawX - touchX).toInt()
                        val dy = (event.rawY - touchY).toInt()
                        if (!dragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                            dragging = true
                            pressFeedbackView?.alpha = 1.0f
                        }
                        if (dragging) {
                            val maxX = (metrics.widthPixels - container.width).coerceAtLeast(0)
                            val maxY = (metrics.heightPixels - container.height).coerceAtLeast(0)
                            params.x = (initX + dx).coerceIn(0, maxX)
                            params.y = (initY + dy).coerceIn(0, maxY)
                            try {
                                windowManager.updateViewLayout(container, params)
                            } catch (_: Exception) {}
                        }
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        pressFeedbackView?.alpha = 1.0f
                        if (dragging) {
                            WidgetPrefs.savePosition(appCtx, params.x, params.y)
                        } else {
                            onTap?.invoke()
                        }
                        true
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        pressFeedbackView?.alpha = 1.0f
                        true
                    }
                    else -> false
                }
            }
        }

        container.setOnTouchListener(makeInteractiveTouch(null, null))
        headerRow.setOnTouchListener(makeInteractiveTouch(null, null))
        progPanel.setOnTouchListener(makeInteractiveTouch(null, null))
        toggleBtn.setOnTouchListener(makeInteractiveTouch(toggleBtn) { onFloatingStartStopClicked(appCtx) })
        collapseBtn.setOnTouchListener(makeInteractiveTouch(collapseBtn) {
            isCollapsed = !isCollapsed
            progPanel.visibility = if (isCollapsed) View.GONE else View.VISIBLE
            container.minimumWidth = if (isCollapsed) 148.dp() else 184.dp()
            collapseBtn.text = if (isCollapsed) "+" else "–"
        })
        closeBtn.setOnTouchListener(makeInteractiveTouch(closeBtn) {
            // ONLY manual ✕ clears pin & removes widget; if match is active, engine keeps running via top HUD!
            WidgetPrefs.setPinned(appCtx, false)
            if (BotLogBus.running.value) {
                Toast.makeText(appCtx, "Widget closed — match continuing in top HUD ✓", Toast.LENGTH_SHORT).show()
            }
            hide(appCtx)
        })

        try {
            windowManager.addView(container, params)
            rootView = container
            dotView = dot
            tvStageTitle = stageTitle
            tvModePill = modePill
            btnCollapse = collapseBtn
            btnClose = closeBtn
            progressPanel = progPanel
            tvPlanBadge = planBadge
            tvBlocks = blocksTxt
            miniProgress = bar
            btnToggle = toggleBtn
            isCollapsed = false
            WidgetPrefs.setPinned(appCtx, true)
            _visibleFlow.value = true
            startObserving(appCtx, dp)
            if (!fromRestore) {
                BotEngineController.anchorForWidget(appCtx)
            }
        } catch (e: Exception) {
            BotLogBus.log("Widget Error: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    fun refreshModePill(ctx: Context) {
        val cfg = BotConfig.load(ctx.applicationContext)
        tvModePill?.text = if (cfg.isTrioMode) "3P" else "1P"
    }

    private fun onFloatingStartStopClicked(appCtx: Context) {
        if (BotLogBus.running.value) {
            BotEngineController.stop(appCtx, preserveCompleted = false)
        } else {
            val cfg = BotConfig.load(appCtx)
            tvModePill?.text = if (cfg.isTrioMode) "3P" else "1P"
            if (cfg.leaderUid <= 0L || cfg.leaderSecret.isBlank()) {
                Toast.makeText(appCtx, "Enter your Leader UID & Secret in Alpaca Pro first", Toast.LENGTH_SHORT).show()
                val openMain = Intent(appCtx, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                appCtx.startActivity(openMain)
                return
            }
            BotEngineController.start(appCtx)
        }
    }

    private fun startObserving(appCtx: Context, dp: Float) {
        obsJob?.cancel()
        obsJob = scope.launch {
            launch {
                BotLogBus.running.collectLatest { isRunning ->
                    val b = btnToggle ?: return@collectLatest
                    b.text = if (isRunning) "■  STOP" else "▶  START"
                    val bg = b.background as? GradientDrawable
                    bg?.setColor(if (isRunning) Color.parseColor("#E11D48") else Color.parseColor("#059669"))
                    val cfg = BotConfig.load(appCtx)
                    tvModePill?.text = if (cfg.isTrioMode) "3P" else "1P"
                }
            }
            launch {
                BotLogBus.progress.collectLatest { p ->
                    val title = tvStageTitle ?: return@collectLatest
                    val plan = tvPlanBadge ?: return@collectLatest
                    val blocks = tvBlocks ?: return@collectLatest
                    val bar = miniProgress ?: return@collectLatest
                    val dot = dotView?.background as? GradientDrawable
                    val cardBg = rootView?.background as? GradientDrawable

                    title.text = when (p.stageBadge) {
                        "STAGE 1" -> "Stage 1"
                        "STAGE 2" -> "Stage 2"
                        "FINISHING" -> "Hold 45s"
                        "COMPLETE" -> "Done ✓"
                        "WAITING" -> "Listening"
                        else -> "Ready"
                    }

                    if (p.planStatus.isNotEmpty() && p.totalBlocks > 0) {
                        plan.visibility = View.VISIBLE
                        val isFull = p.planStatus == "FULL"
                        plan.text = if (isFull) {
                            "FULL ${p.plannedBlocks}/${p.totalBlocks} ✓"
                        } else {
                            "PARTIAL ${p.plannedBlocks}/${p.totalBlocks}"
                        }
                        (plan.background as? GradientDrawable)?.setColor(
                            if (isFull) Color.parseColor("#059669") else Color.parseColor("#D97706")
                        )
                    } else {
                        plan.visibility = View.GONE
                    }

                    val tPart = if (p.elapsedLabel.isNotEmpty()) " • ${p.elapsedLabel}" else ""
                    blocks.text = if (p.totalBlocks > 0) {
                        "${p.clearedBlocks}/${p.totalBlocks} (${p.percent}%)$tPart"
                    } else if (p.elapsedLabel.isNotEmpty()) {
                        "${p.headline} • ${p.elapsedLabel}"
                    } else {
                        p.headline
                    }

                    bar.progress = p.percent

                    val accentHex = when (p.stageBadge) {
                        "COMPLETE" -> "#10B981"
                        "STAGE 1", "STAGE 2" -> "#818CF8"
                        "FINISHING" -> "#FBBF24"
                        "WAITING" -> "#38BDF8"
                        else -> "#38BDF8"
                    }
                    dot?.setColor(Color.parseColor(accentHex))
                    val strokeHex = when (p.stageBadge) {
                        "COMPLETE" -> "#DD10B981"
                        "STAGE 1", "STAGE 2" -> if (p.planStatus == "FULL") "#DD10B981" else "#DD6366F1"
                        "FINISHING" -> "#DDF59E0B"
                        "WAITING" -> "#DD0EA5E9"
                        else -> "#AA6366F1"
                    }
                    cardBg?.setStroke((2 * dp).toInt().coerceAtLeast(2), Color.parseColor(strokeHex))
                }
            }
        }
    }

    fun hide(ctx: Context) {
        WidgetPrefs.setPinned(ctx.applicationContext, false)
        hideInternalOnly()
        BotEngineController.onWidgetManuallyClosed(ctx.applicationContext)
    }

    internal fun hideInternalOnly() {
        obsJob?.cancel()
        obsJob = null
        val v = rootView
        rootView = null
        if (v != null) {
            try {
                wm?.removeView(v)
            } catch (_: Exception) {}
        }
        dotView = null
        tvStageTitle = null
        tvModePill = null
        btnCollapse = null
        btnClose = null
        progressPanel = null
        tvPlanBadge = null
        tvBlocks = null
        miniProgress = null
        btnToggle = null
        _visibleFlow.value = false
    }

    private var bannerView: LinearLayout? = null
    private var bannerWm: WindowManager? = null
    private var bannerHideRun: Runnable? = null

    /**
     * Shows a sleek, animated, non-blocking Completion Toast Pill right OVER WePlay!
     * Uses FLAG_NOT_TOUCHABLE | FLAG_NOT_FOCUSABLE so it never blocks game taps.
     * Falls back to a clean Android Toast if overlay permission isn't granted.
     */
    fun showCompletionBannerOverWePlay(
        ctx: Context,
        isFull: Boolean,
        cleared: Int,
        total: Int,
        timeLabel: String,
        wins: Int
    ) {
        val appCtx = ctx.applicationContext
        mainHandler.post {
            val pct = if (total > 0) ((cleared * 100) / total).coerceIn(0, 100) else 100
            val titleTxt = if (isFull) "🏆 FULL PUZZLE CLEARED ✓" else "⚡ STAGE 2 COMPLETE"
            val tPart = if (timeLabel.isNotBlank()) " • $timeLabel" else ""
            val subTxt = if (total > 0) {
                "$cleared/$total Blocks ($pct%)$tPart • 🔥 $wins Win${if (wins == 1) "" else "s"}"
            } else {
                "Match Complete$tPart • Auto-Stopped"
            }

            if (!canDraw(appCtx)) {
                Toast.makeText(appCtx, "$titleTxt — $subTxt", Toast.LENGTH_LONG).show()
                return@post
            }

            dismissCompletionBannerNow()

            val overlayCtx: Context = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                try {
                    val dm = appCtx.getSystemService(Context.DISPLAY_SERVICE) as android.hardware.display.DisplayManager
                    val defDisp = dm.getDisplay(android.view.Display.DEFAULT_DISPLAY)
                    if (defDisp != null) {
                        appCtx.createDisplayContext(defDisp)
                            .createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null)
                    } else appCtx
                } catch (_: Exception) { appCtx }
            } else appCtx

            val winMgr = overlayCtx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val metrics = appCtx.resources.displayMetrics
            val dp = metrics.density
            fun Int.dp(): Int = (this * dp).toInt()

            val accentHex = if (isFull) "#00F5A0" else "#FFB800"
            val bgStart = if (isFull) "#F2071D18" else "#F2201606"
            val bgEnd = if (isFull) "#F2091522" else "#F2141008"

            val card = LinearLayout(appCtx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(16.dp(), 11.dp(), 16.dp(), 11.dp())
                background = GradientDrawable(
                    GradientDrawable.Orientation.LEFT_RIGHT,
                    intArrayOf(Color.parseColor(bgStart), Color.parseColor(bgEnd))
                ).apply {
                    cornerRadius = 20.dp().toFloat()
                    setStroke(2.dp(), Color.parseColor(accentHex))
                }
                elevation = 20.dp().toFloat()
                alpha = 0f
                translationY = -44f * dp
            }

            val tvT = TextView(appCtx).apply {
                text = titleTxt
                textSize = 13.5f
                setTextColor(Color.parseColor(accentHex))
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                maxLines = 1
            }
            val tvS = TextView(appCtx).apply {
                text = subTxt
                textSize = 11.5f
                setTextColor(Color.parseColor("#EEF5FC"))
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                maxLines = 1
                setPadding(0, 2.dp(), 0, 0)
            }
            card.addView(tvT)
            card.addView(tvS)

            val typeFlag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            }

            val params = WindowManager.LayoutParams(
                (metrics.widthPixels - 36.dp()).coerceIn(240.dp(), 360.dp()),
                WindowManager.LayoutParams.WRAP_CONTENT,
                typeFlag,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                y = 48.dp()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }

            try {
                winMgr.addView(card, params)
                bannerView = card
                bannerWm = winMgr
                card.animate()
                    .alpha(1f)
                    .translationY(0f)
                    .setDuration(300L)
                    .setInterpolator(android.view.animation.OvershootInterpolator(1.15f))
                    .start()

                val hideTask = Runnable {
                    val v = bannerView ?: return@Runnable
                    v.animate()
                        .alpha(0f)
                        .translationY(-36f * dp)
                        .setDuration(240L)
                        .withEndAction { dismissCompletionBannerNow() }
                        .start()
                }
                bannerHideRun = hideTask
                mainHandler.postDelayed(hideTask, 3900L)
            } catch (_: Exception) {
                Toast.makeText(appCtx, "$titleTxt — $subTxt", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun dismissCompletionBannerNow() {
        bannerHideRun?.let { mainHandler.removeCallbacks(it) }
        bannerHideRun = null
        val v = bannerView
        bannerView = null
        if (v != null) {
            try { bannerWm?.removeView(v) } catch (_: Exception) {}
        }
        bannerWm = null
    }

}
