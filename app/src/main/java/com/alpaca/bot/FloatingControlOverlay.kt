package com.alpaca.bot

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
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
    private var btnToggle: TextView? = null
    private var tvMiniStatus: TextView? = null
    private var obsJob: Job? = null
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
            gravity = Gravity.CENTER
            setPadding(10.dp(), 6.dp(), 10.dp(), 6.dp())
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#E60F172A"))
                cornerRadius = 18.dp().toFloat()
                setStroke(2.dp(), Color.parseColor("#334155"))
            }
            elevation = 8.dp().toFloat()
        }

        val toggleBtn = TextView(appCtx).apply {
            text = if (BotLogBus.running.value) "STOP" else "START"
            textSize = 13f
            setTextColor(Color.BLACK)
            gravity = Gravity.CENTER
            setPadding(14.dp(), 6.dp(), 14.dp(), 6.dp())
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            background = GradientDrawable().apply {
                setColor(if (BotLogBus.running.value) Color.parseColor("#EF4444") else Color.parseColor("#22C55E"))
                cornerRadius = 12.dp().toFloat()
            }
        }

        val miniStatus = TextView(appCtx).apply {
            text = "IDLE"
            textSize = 10f
            setTextColor(Color.parseColor("#CBD5E1"))
            gravity = Gravity.CENTER
            setPadding(0, 3.dp(), 0, 0)
            maxLines = 1
        }

        container.addView(toggleBtn)
        container.addView(miniStatus)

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
            x = 20.dp()
            y = 180.dp()
        }

        // Smooth drag + click detection on the floating pill
        var initX = 0
        var initY = 0
        var touchX = 0f
        var touchY = 0f
        var moved = false

        val touchListener = View.OnTouchListener { _, event ->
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
                        onFloatingButtonClicked(appCtx)
                    }
                    true
                }
                else -> false
            }
        }

        container.setOnTouchListener(touchListener)
        toggleBtn.setOnTouchListener(touchListener)

        try {
            windowManager.addView(container, params)
            rootView = container
            btnToggle = toggleBtn
            tvMiniStatus = miniStatus
            startObserving()
        } catch (e: Exception) {
            BotLogBus.log("Overlay error: ${e.message}")
        }
    }

    private fun onFloatingButtonClicked(appCtx: Context) {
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
                    bg?.setColor(if (isRunning) Color.parseColor("#EF4444") else Color.parseColor("#22C55E"))
                }
            }
            launch {
                BotLogBus.status.collectLatest { st ->
                    val tv = tvMiniStatus ?: return@collectLatest
                    val compact = when {
                        st.contains("225/225") -> "225/225"
                        st.contains("Holding") -> "HOLD 45s"
                        st.contains("Solving") || st.contains("Pass 1") -> "SOLVING"
                        st.contains("Stage 1") -> "STAGE 1"
                        st.contains("Armed") || st.contains("Waiting") -> "WAITING"
                        st.contains("Syncing") -> "NTP..."
                        st.contains("IDLE") || st.contains("Stopped") -> "IDLE"
                        else -> st.take(10)
                    }
                    tv.text = compact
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
        btnToggle = null
        tvMiniStatus = null
    }
}
