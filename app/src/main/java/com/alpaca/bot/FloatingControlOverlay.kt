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
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlin.math.abs

object FloatingControlOverlay {
    private var wm: WindowManager? = null
    private var rootView: LinearLayout? = null
    private var dotView: View? = null
    private var tvStageTitle: TextView? = null
    private var btnCollapse: TextView? = null
    private var progressPanel: LinearLayout? = null
    private var tvBlocks: TextView? = null
    private var miniProgress: ProgressBar? = null
    private var btnToggle: TextView? = null
    private var obsJob: Job? = null
    private var isCollapsed: Boolean = false
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    val isShowing: Boolean get() = rootView != null

    fun canDraw(ctx: Context): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(ctx)
    }

    fun show(ctx: Context) {
        if (rootView != null) return
        if (!canDraw(ctx)) return

        val appCtx = ctx.applicationContext
        val windowManager = appCtx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        wm = windowManager

        val dp = appCtx.resources.displayMetrics.density
        fun Int.dp(): Int = (this * dp).toInt()

        val container = LinearLayout(appCtx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(12.dp(), 10.dp(), 12.dp(), 10.dp())
            minimumWidth = 148.dp()
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#EB111827"))
                cornerRadius = 18.dp().toFloat()
                setStroke(1.dp(), Color.parseColor("#666366F1"))
            }
            elevation = 10.dp().toFloat()
        }

        // Top Header Row: status dot + stage label + collapse toggle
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
            textSize = 11f
            setTextColor(Color.parseColor("#F8FAFC"))
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            maxLines = 1
        }

        val collapseBtn = TextView(appCtx).apply {
            text = "–"
            textSize = 13f
            setTextColor(Color.parseColor("#94A3B8"))
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(6.dp(), 0, 2.dp(), 0)
        }

        headerRow.addView(dot)
        headerRow.addView(stageTitle)
        headerRow.addView(collapseBtn)

        // Expandable Progress Panel (Block Counter + Live Bar)
        val progPanel = LinearLayout(appCtx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 6.dp(), 0, 6.dp())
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

        // Action Start / Stop Button
        val toggleBtn = TextView(appCtx).apply {
            text = if (BotLogBus.running.value) "STOP" else "START"
            textSize = 12f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(12.dp(), 7.dp(), 12.dp(), 7.dp())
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

        // Smooth drag anywhere on the card
        var initX = 0
        var initY = 0
        var touchX = 0f
        var touchY = 0f
        var moved = false

        fun makeDragListener(onTap: (() -> Unit)?): View.OnTouchListener {
            return View.OnTouchListener { _, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        initX = params.x
                        initY = params.y
                        touchX = event.rawX
                        touchY = event.rawY
                        moved = false
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = (event.rawX - touchX).toInt()
                        val dy = (event.rawY - touchY).toInt()
                        if (abs(dx) > 6 || abs(dy) > 6) moved = true
                        params.x = initX + dx
                        params.y = initY + dy
                        try {
                            windowManager.updateViewLayout(container, params)
                        } catch (_: Exception) {}
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (!moved) {
                            onTap?.invoke()
                        }
                        true
                    }
                    else -> false
                }
            }
        }

        container.setOnTouchListener(makeDragListener(null))
        headerRow.setOnTouchListener(makeDragListener(null))
        progPanel.setOnTouchListener(makeDragListener(null))
        toggleBtn.setOnTouchListener(makeDragListener { onFloatingStartStopClicked(appCtx) })
        collapseBtn.setOnTouchListener(makeDragListener {
            isCollapsed = !isCollapsed
            progPanel.visibility = if (isCollapsed) View.GONE else View.VISIBLE
            collapseBtn.text = if (isCollapsed) "+" else "–"
        })

        try {
            windowManager.addView(container, params)
            rootView = container
            dotView = dot
            tvStageTitle = stageTitle
            btnCollapse = collapseBtn
            progressPanel = progPanel
            tvBlocks = blocksTxt
            miniProgress = bar
            btnToggle = toggleBtn
            isCollapsed = false
            startObserving()
        } catch (_: Exception) {}
    }

    private fun onFloatingStartStopClicked(appCtx: Context) {
        if (BotLogBus.running.value) {
            val stopIntent = Intent(appCtx, BotForegroundService::class.java).apply {
                action = BotForegroundService.ACTION_STOP
            }
            appCtx.startService(stopIntent)
        } else {
            val cfg = BotConfig.load(appCtx)
            if (cfg.leaderUid <= 0L || cfg.leaderSecret.isBlank()) {
                val openMain = Intent(appCtx, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                appCtx.startActivity(openMain)
                return
            }
            val startIntent = Intent(appCtx, BotForegroundService::class.java).apply {
                action = BotForegroundService.ACTION_START
            }
            ContextCompat.startForegroundService(appCtx, startIntent)
        }
    }

    private fun startObserving() {
        obsJob?.cancel()
        obsJob = scope.launch {
            launch {
                BotLogBus.running.collectLatest { isRunning ->
                    val b = btnToggle ?: return@collectLatest
                    b.text = if (isRunning) "STOP" else "START"
                    val bg = b.background as? GradientDrawable
                    bg?.setColor(if (isRunning) Color.parseColor("#F43F5E") else Color.parseColor("#10B981"))
                }
            }
            launch {
                BotLogBus.progress.collectLatest { p ->
                    val title = tvStageTitle ?: return@collectLatest
                    val blocks = tvBlocks ?: return@collectLatest
                    val bar = miniProgress ?: return@collectLatest
                    val dot = dotView?.background as? GradientDrawable

                    title.text = when (p.stageBadge) {
                        "STAGE 1" -> "Stage 1"
                        "STAGE 2" -> "Stage 2"
                        "FINISHING" -> "Finishing"
                        "COMPLETE" -> "Complete ✓"
                        "WAITING" -> "Waiting..."
                        else -> "Ready"
                    }

                    blocks.text = if (p.totalBlocks > 0) {
                        "${p.clearedBlocks} / ${p.totalBlocks} blocks (${p.percent}%)"
                    } else {
                        p.headline
                    }

                    bar.progress = p.percent

                    val dotColor = when (p.stageBadge) {
                        "COMPLETE" -> "#10B981"
                        "STAGE 1", "STAGE 2" -> "#6366F1"
                        "FINISHING" -> "#F59E0B"
                        "WAITING" -> "#38BDF8"
                        else -> "#64748B"
                    }
                    dot?.setColor(Color.parseColor(dotColor))
                }
            }
        }
    }

    fun hide() {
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
        btnCollapse = null
        progressPanel = null
        tvBlocks = null
        miniProgress = null
        btnToggle = null
    }
}
