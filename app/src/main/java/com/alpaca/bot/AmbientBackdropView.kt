package com.alpaca.bot

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.cos
import kotlin.math.sin

/**
 * Ultra-lightweight reactive 3D space backdrop with perspective floor grid and drifting aurora orbs.
 * Zero allocations in onDraw(); automatically pauses animation when backgrounded.
 */
class AmbientBackdropView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var primaryAccent: Int = Color.parseColor("#00F5A0")
    private var secondaryAccent: Int = Color.parseColor("#00D4FF")
    private var isWindowVis: Boolean = true
    private var phase: Float = 0f
    private var anim: ValueAnimator? = null

    private var cachedRadius: Float = 0f
    private var cachedPrimary: Int = 0
    private var cachedSecondary: Int = 0

    private val orbPaint1 = Paint(Paint.ANTI_ALIAS_FLAG)
    private val orbPaint2 = Paint(Paint.ANTI_ALIAS_FLAG)
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = resources.displayMetrics.density * 0.9f
    }

    fun setThemeMood(stageBadge: String, planStatus: String, isRunning: Boolean) {
        val (p, s) = when {
            stageBadge == "COMPLETE" && planStatus != "PARTIAL" ->
                Color.parseColor("#00F5A0") to Color.parseColor("#00D4FF")
            stageBadge == "FINISHING" || planStatus == "PARTIAL" ->
                Color.parseColor("#FFB800") to Color.parseColor("#FF7A00")
            stageBadge == "STAGE 1" || stageBadge == "STAGE 2" ->
                Color.parseColor("#00D4FF") to Color.parseColor("#00F5A0")
            isRunning || stageBadge == "WAITING" ->
                Color.parseColor("#00D4FF") to Color.parseColor("#6366F1")
            else ->
                Color.parseColor("#00F5A0") to Color.parseColor("#0088CC")
        }
        if (p != primaryAccent || s != secondaryAccent) {
            primaryAccent = p
            secondaryAccent = s
            cachedPrimary = 0
            cachedSecondary = 0
            if (isWindowVis && visibility == VISIBLE) invalidate()
        }
    }

    private fun ensureAnim() {
        if (!isWindowVis || visibility != VISIBLE) {
            stopAnim()
            return
        }
        if (anim?.isRunning == true) return
        anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 14000L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                phase = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun stopAnim() {
        anim?.cancel()
        anim = null
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        isWindowVis = (visibility == VISIBLE)
        ensureAnim()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        isWindowVis = (windowVisibility == VISIBLE)
        ensureAnim()
    }

    override fun onDetachedFromWindow() {
        isWindowVis = false
        stopAnim()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val orbR = w * 0.62f
        if (orbR != cachedRadius || primaryAccent != cachedPrimary || secondaryAccent != cachedSecondary) {
            cachedRadius = orbR
            cachedPrimary = primaryAccent
            cachedSecondary = secondaryAccent
            orbPaint1.shader = RadialGradient(
                0f, 0f, orbR.coerceAtLeast(1f),
                intArrayOf((primaryAccent and 0x00FFFFFF) or (0x24 shl 24), Color.TRANSPARENT),
                floatArrayOf(0f, 1f),
                Shader.TileMode.CLAMP
            )
            orbPaint2.shader = RadialGradient(
                0f, 0f, orbR.coerceAtLeast(1f),
                intArrayOf((secondaryAccent and 0x00FFFFFF) or (0x1E shl 24), Color.TRANSPARENT),
                floatArrayOf(0f, 1f),
                Shader.TileMode.CLAMP
            )
        }

        val angle = phase * (Math.PI * 2.0)

        // Drifting top-right aurora orb (translated, zero shader reallocation!)
        val x1 = w * 0.78f + (cos(angle) * w * 0.10).toFloat()
        val y1 = h * 0.16f + (sin(angle) * h * 0.05).toFloat()
        canvas.save()
        canvas.translate(x1, y1)
        canvas.drawCircle(0f, 0f, orbR, orbPaint1)
        canvas.restore()

        // Drifting lower-left aurora orb
        val x2 = w * 0.18f + (sin(angle) * w * 0.09).toFloat()
        val y2 = h * 0.68f + (cos(angle) * h * 0.05).toFloat()
        canvas.save()
        canvas.translate(x2, y2)
        canvas.drawCircle(0f, 0f, orbR, orbPaint2)
        canvas.restore()

        // Subtle 3D Perspective Cyber-Floor Grid at bottom 24%
        val horizonY = h * 0.76f
        val floorH = h - horizonY
        gridPaint.color = (secondaryAccent and 0x00FFFFFF) or (0x12 shl 24)
        val hLines = 6
        for (i in 0..hLines) {
            val u = ((i.toFloat() / hLines) + phase) % 1.0f
            val y = horizonY + (u * u) * floorH
            val alpha = (u * 26f).toInt().coerceIn(4, 28)
            gridPaint.alpha = alpha
            canvas.drawLine(0f, y, w, y, gridPaint)
        }
        gridPaint.alpha = 18
        val vCols = 8
        val vanishX = w * 0.5f
        for (c in -vCols / 2..vCols / 2) {
            val bottomX = vanishX + c * (w * 0.24f)
            val topX = vanishX + c * (w * 0.06f)
            canvas.drawLine(topX, horizonY, bottomX, h, gridPaint)
        }
    }
}
