package com.alpaca.bot

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.Toast

/**
 * Dedicated Animated System-Overlay Milestone Toast Engine (Draws directly OVER WePlay).
 * Features hardware-accelerated sweeping specular sheen, live shrinking progress drain bar,
 * glowing neon rim, and spring slide-in/out — strictly FLAG_NOT_TOUCHABLE so it NEVER
 * blocks a single tap inside WePlay!
 */
object OverlayToastEngine {

    enum class Tone { MINT, CYAN, AMBER, CRIMSON }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var currentView: AnimatedPillCanvasView? = null
    private var currentWm: WindowManager? = null
    private var hideRunnable: Runnable? = null

    fun showOverWePlay(
        ctx: Context,
        tone: Tone,
        iconBadge: String,
        title: String,
        subtitle: String,
        durationMs: Long = 3400L
    ) {
        val appCtx = ctx.applicationContext
        mainHandler.post {
            if (!FloatingControlOverlay.canDraw(appCtx)) {
                val msg = if (subtitle.isNotBlank()) "$title — $subtitle" else title
                Toast.makeText(appCtx, msg, Toast.LENGTH_SHORT).show()
                return@post
            }

            dismissNow()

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

            val pillView = AnimatedPillCanvasView(appCtx, tone, iconBadge, title, subtitle, durationMs).apply {
                alpha = 0f
                translationY = -48f * dp
                scaleX = 0.92f
                scaleY = 0.92f
            }

            val typeFlag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            }

            val wPx = (metrics.widthPixels - (32f * dp).toInt()).coerceIn((250f * dp).toInt(), (368f * dp).toInt())
            val hPx = (64f * dp).toInt()
            val params = WindowManager.LayoutParams(
                wPx,
                hPx,
                typeFlag,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                y = (44f * dp).toInt()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }

            try {
                winMgr.addView(pillView, params)
                currentView = pillView
                currentWm = winMgr
                pillView.startMotion()
                pillView.animate()
                    .alpha(1f)
                    .translationY(0f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(290L)
                    .setInterpolator(OvershootInterpolator(1.18f))
                    .start()

                val hideTask = Runnable {
                    val v = currentView ?: return@Runnable
                    v.animate()
                        .alpha(0f)
                        .translationY(-36f * dp)
                        .scaleX(0.94f)
                        .scaleY(0.94f)
                        .setDuration(230L)
                        .setInterpolator(DecelerateInterpolator())
                        .withEndAction { dismissNow() }
                        .start()
                }
                hideRunnable = hideTask
                mainHandler.postDelayed(hideTask, durationMs)
            } catch (_: Exception) {
                val msg = if (subtitle.isNotBlank()) "$title — $subtitle" else title
                Toast.makeText(appCtx, msg, Toast.LENGTH_SHORT).show()
            }
        }
    }

    fun dismissNow() {
        hideRunnable?.let { mainHandler.removeCallbacks(it) }
        hideRunnable = null
        val v = currentView
        currentView = null
        if (v != null) {
            v.stopMotion()
            try { currentWm?.removeView(v) } catch (_: Exception) {}
        }
        currentWm = null
    }

    private class AnimatedPillCanvasView(
        ctx: Context,
        private val tone: Tone,
        private val iconBadge: String,
        private val titleText: String,
        private val subText: String,
        private val totalDurationMs: Long
    ) : View(ctx) {

        private val dm = resources.displayMetrics
        private fun dp(v: Float): Float = v * dm.density
        private fun sp(v: Float): Float = v * dm.scaledDensity

        private val bgRect = RectF()
        private val barRect = RectF()
        private val clipPath = Path()
        private val sheenMatrix = Matrix()

        private var cachedW = 0
        private var cachedH = 0
        private var animFrac = 0f
        private var anim: ValueAnimator? = null

        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = dp(1.7f) }
        private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val badgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val barBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = Color.parseColor("#28FFFFFF") }
        private val barFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textSize = sp(15f)
        }
        private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.LEFT
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textSize = sp(12.8f)
        }
        private val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.LEFT
            color = Color.parseColor("#DCE8F5")
            textSize = sp(10.8f)
        }

        private val accentColor: Int = when (tone) {
            Tone.MINT -> Color.parseColor("#00F5A0")
            Tone.CYAN -> Color.parseColor("#00D4FF")
            Tone.AMBER -> Color.parseColor("#FFB800")
            Tone.CRIMSON -> Color.parseColor("#FF3366")
        }
        private val bgStart: Int = when (tone) {
            Tone.MINT -> Color.parseColor("#F5061D17")
            Tone.CYAN -> Color.parseColor("#F5071726")
            Tone.AMBER -> Color.parseColor("#F5211606")
            Tone.CRIMSON -> Color.parseColor("#F5240811")
        }
        private val bgEnd: Int = Color.parseColor("#F50A111C")

        fun startMotion() {
            stopMotion()
            anim = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = totalDurationMs
                interpolator = LinearInterpolator()
                addUpdateListener {
                    animFrac = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }

        fun stopMotion() {
            anim?.cancel()
            anim = null
        }

        override fun onDetachedFromWindow() {
            stopMotion()
            super.onDetachedFromWindow()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return

            val pad = dp(2f)
            val rad = dp(18f)
            bgRect.set(pad, pad, w - pad, h - pad)

            if (width != cachedW || height != cachedH) {
                cachedW = width
                cachedH = height
                bgPaint.shader = LinearGradient(0f, 0f, w, h, bgStart, bgEnd, Shader.TileMode.CLAMP)
                sheenPaint.shader = LinearGradient(
                    0f, 0f, w * 0.28f, h * 0.5f,
                    intArrayOf(Color.TRANSPARENT, Color.parseColor("#30FFFFFF"), Color.TRANSPARENT),
                    floatArrayOf(0f, 0.5f, 1f),
                    Shader.TileMode.CLAMP
                )
                clipPath.reset()
                clipPath.addRoundRect(bgRect, rad, rad, Path.Direction.CW)
            }

            // 1. Frosted Dark Gradient Card
            canvas.drawRoundRect(bgRect, rad, rad, bgPaint)

            // 2. Smooth Sweeping Specular Light Sheen
            canvas.save()
            canvas.clipPath(clipPath)
            val sheenX = ((animFrac * 2.4f) % 1.6f - 0.3f) * w
            sheenMatrix.setTranslate(sheenX, 0f)
            sheenPaint.shader?.setLocalMatrix(sheenMatrix)
            canvas.drawRect(bgRect, sheenPaint)

            // 3. Animated Live Drain Bar at Bottom Edge
            val barH = dp(3.0f)
            val barY = bgRect.bottom - barH
            barRect.set(bgRect.left, barY, bgRect.right, bgRect.bottom)
            canvas.drawRect(barRect, barBgPaint)
            barFillPaint.color = accentColor
            barRect.set(bgRect.left, barY, bgRect.left + bgRect.width() * (1f - animFrac).coerceIn(0f, 1f), bgRect.bottom)
            canvas.drawRect(barRect, barFillPaint)
            canvas.restore()

            // 4. Glowing Neon Rim
            rimPaint.color = accentColor
            canvas.drawRoundRect(bgRect, rad, rad, rimPaint)

            // 5. Left Luminous Icon Badge Circle
            val iconCx = dp(28f)
            val iconCy = (h - dp(3f)) * 0.5f
            badgeBgPaint.color = (accentColor and 0x00FFFFFF) or (0x2E shl 24)
            canvas.drawCircle(iconCx, iconCy, dp(16f), badgeBgPaint)
            iconPaint.color = accentColor
            val ity = iconCy - (iconPaint.descent() + iconPaint.ascent()) * 0.5f
            canvas.drawText(iconBadge, iconCx, ity, iconPaint)

            // 6. Crisp Headline & Layman Subtitle
            val txtX = dp(52f)
            val maxTxtW = (w - txtX - dp(14f)).coerceAtLeast(dp(60f))
            titlePaint.color = accentColor
            canvas.drawText(ellipsize(titleText, titlePaint, maxTxtW), txtX, dp(25.5f), titlePaint)
            if (subText.isNotBlank()) {
                canvas.drawText(ellipsize(subText, subPaint, maxTxtW), txtX, dp(43.5f), subPaint)
            }
        }

        private fun ellipsize(str: String, paint: Paint, maxW: Float): String {
            if (paint.measureText(str) <= maxW) return str
            var end = str.length
            while (end > 3 && paint.measureText(str, 0, end) + paint.measureText("...") > maxW) end--
            return str.substring(0, end) + "..."
        }
    }
}
