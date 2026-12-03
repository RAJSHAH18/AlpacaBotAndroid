package com.alpaca.bot

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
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
    private var tvBlocks: TextView? = null
    private var miniProgress: ProgressBar? = null
    private var btnToggle: TextView? = null
    private var obsJob: Job? = null
    private var isCollapsed: Boolean = false
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private val _visibleFlow = MutableStateFlow(false)
    val visibleFlow: StateFlow<Boolean> = _visibleFlow

    val isShowing: Boolean get() = rootView != null

    fun canDraw(ctx: Context): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(ctx)
    }

    fun show(ctx: Context) {
        if (rootView != null) {
            BotEngineController.anchorForWidget(ctx)
            return
        }
        if (!canDraw(ctx)) return

        val appCtx = ctx.applicationContext
        val windowManager = appCtx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        wm = windowManager

        val metrics = appCtx.resources.displayMetrics
        val dp = metrics.density
        fun Int.dp(): Int = (this * dp).toInt()
        val touchSlop = ViewConfiguration.get(appCtx).scaledTouchSlop.coerceAtLeast(10.dp())
        val cfg = BotConfig.load(appCtx)

        val container = LinearLayout(appCtx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(12.dp(), 10.dp(), 12.dp(), 10.dp())
            minimumWidth = 176.dp()
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#F20B1222"))
                cornerRadius = 20.dp().toFloat()
                setStroke(1.dp(), Color.parseColor("#886366F1"))
            }
            elevation = 14.dp().toFloat()
        }

        // Top Header Row: live dot + stage label + mode pill + minimize (–) + close/remove (✕)
        val headerRow = LinearLayout(appCtx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val dot = View(appCtx).apply {
            layoutParams = LinearLayout.LayoutParams(8.dp(), 8.dp()).apply {
                marginEnd = 6.dp()
            }
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#64748B"))
            }
        }

        val stageTitle = TextView(appCtx).apply {
            text = "Ready"
            textSize = 11.5f
            setTextColor(Color.parseColor("#F8FAFC"))
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            maxLines = 1
        }

        val modePill = TextView(appCtx).apply {
            text = if (cfg.isTrioMode) "3P" else "1P"
            textSize = 9.5f
            setTextColor(Color.parseColor("#38BDF8"))
            typeface = Typeface.DEFAULT_BOLD
            setPadding(6.dp(), 2.dp(), 6.dp(), 2.dp())
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#240EA5E9"))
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
            setTextColor(Color.parseColor("#CBD5E1"))
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#22304C"))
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
                setColor(Color.parseColor("#33F43F5E"))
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

        // Expandable Progress Panel (Live Block Counter + Gradient Bar)
        val progPanel = LinearLayout(appCtx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 7.dp(), 0, 7.dp())
        }

        val blocksTxt = TextView(appCtx).apply {
            text = "Tap Start to play"
            textSize = 11f
            setTextColor(Color.parseColor("#CBD5E1"))
            maxLines = 1
        }

        val bar = ProgressBar(appCtx, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            progressDrawable = ContextCompat.getDrawable(appCtx, R.drawable.progress_gradient)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                6.dp()
            ).apply {
                topMargin = 5.dp()
            }
        }

        progPanel.addView(blocksTxt)
        progPanel.addView(bar)

        // Full-Width Tactile START / STOP Button
        val toggleBtn = TextView(appCtx).apply {
            text = if (BotLogBus.running.value) "■  STOP" else "▶  START"
            textSize = 12.5f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(12.dp(), 8.dp(), 12.dp(), 8.dp())
            typeface = Typeface.DEFAULT_BOLD
            background = GradientDrawable().apply {
                setColor(if (BotLogBus.running.value) Color.parseColor("#F43F5E") else Color.parseColor("#10B981"))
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

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            typeFlag,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 18.dp()
            y = 160.dp()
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
                        if (!dragging) {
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
            container.minimumWidth = if (isCollapsed) 142.dp() else 176.dp()
            collapseBtn.text = if (isCollapsed) "+" else "–"
        })
        closeBtn.setOnTouchListener(makeInteractiveTouch(closeBtn) {
            // Manual ✕: stop engine if running, remove widget, and clear Foreground Service + notifications!
            if (BotLogBus.running.value) {
                BotEngineController.stop(appCtx, preserveCompleted = false)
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
            tvBlocks = blocksTxt
            miniProgress = bar
            btnToggle = toggleBtn
            isCollapsed = false
            _visibleFlow.value = true
            startObserving(appCtx, dp)
            // Anchor process in Foreground Service so Android NEVER kills the floating widget!
            BotEngineController.anchorForWidget(appCtx)
        } catch (_: Exception) {}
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
                    bg?.setColor(if (isRunning) Color.parseColor("#F43F5E") else Color.parseColor("#10B981"))
                    val cfg = BotConfig.load(appCtx)
                    tvModePill?.text = if (cfg.isTrioMode) "3P" else "1P"
                }
            }
            launch {
                BotLogBus.progress.collectLatest { p ->
                    val title = tvStageTitle ?: return@collectLatest
                    val blocks = tvBlocks ?: return@collectLatest
                    val bar = miniProgress ?: return@collectLatest
                    val dot = dotView?.background as? GradientDrawable
                    val cardBg = rootView?.background as? GradientDrawable

                    title.text = when (p.stageBadge) {
                        "STAGE 1" -> "Stage 1"
                        "STAGE 2" -> "Stage 2"
                        "FINISHING" -> "Hold 45s"
                        "COMPLETE" -> "Done ✓"
                        "WAITING" -> "Waiting"
                        else -> "Ready"
                    }

                    blocks.text = if (p.totalBlocks > 0) {
                        "${p.clearedBlocks} / ${p.totalBlocks} • ${p.percent}%"
                    } else {
                        p.headline
                    }

                    bar.progress = p.percent

                    val accentHex = when (p.stageBadge) {
                        "COMPLETE" -> "#10B981"
                        "STAGE 1", "STAGE 2" -> "#6366F1"
                        "FINISHING" -> "#F59E0B"
                        "WAITING" -> "#0EA5E9"
                        else -> "#64748B"
                    }
                    dot?.setColor(Color.parseColor(accentHex))
                    val strokeHex = when (p.stageBadge) {
                        "COMPLETE" -> "#AA10B981"
                        "STAGE 1", "STAGE 2" -> "#AA6366F1"
                        "FINISHING" -> "#AAF59E0B"
                        "WAITING" -> "#AA0EA5E9"
                        else -> "#666366F1"
                    }
                    cardBg?.setStroke((1 * dp).toInt().coerceAtLeast(1), Color.parseColor(strokeHex))
                }
            }
        }
    }

    fun hide(ctx: Context) {
        hideInternalOnly()
        BotEngineController.onWidgetManuallyClosed(ctx.applicationContext)
    }

    internal fun hideInternalOnly() {
        obsJob?.cancel()
        obsJob = null
        val v = rootView
        if (v != null) {
            try {
                wm?.removeView(v)
            } catch (_: Exception) {}
        }
        rootView = null
        dotView = null
        tvStageTitle = null
        tvModePill = null
        btnCollapse = null
        btnClose = null
        progressPanel = null
        tvBlocks = null
        miniProgress = null
        btnToggle = null
        _visibleFlow.value = false
    }
}
