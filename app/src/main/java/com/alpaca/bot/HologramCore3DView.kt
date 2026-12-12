package com.alpaca.bot

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Clean White-Theme 3D Orbital Activity Core HUD.
 * Pure white porcelain center disc with crisp emerald/sky 3D orbital rings and ultra-legible dark text.
 */
class HologramCore3DView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var stageBadge: String = "READY"
    private var headlineText: String = "READY"
    private var subText: String = "ALPACA PRO 5.8"
    private var planTag: String = ""
    private var timerTag: String = ""
    private var targetPercent: Float = 0f
    private var displayPercent: Float = 0f
    private var isActiveRunning: Boolean = false
    private var isWindowVis: Boolean = true
    private var phase: Float = 0f

    private var cachedW: Int = 0
    private var cachedH: Int = 0
    private var cachedAccent: Int = 0
    private var cachedRunning: Boolean = false
    private var cachedSweepFin: Boolean = false
    private var cachedSweepShader: SweepGradient? = null

    private val dm = resources.displayMetrics
    private fun dp(v: Float): Float = v * dm.density
    private fun sp(v: Float): Float = v * dm.scaledDensity

    private val segs = 48
    private val ringX = FloatArray(segs + 1)
    private val ringY = FloatArray(segs + 1)
    private val ringZ = FloatArray(segs + 1)

    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val coreDiscPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val coreSpecPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = Color.parseColor("#E2E8F0")
    }
    private val progressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val orbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val stageTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val mainTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#0F172A")
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val metricTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
    }
    private val pillBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val pillTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }

    private val arcRect = RectF()
    private val pillRect = RectF()
    private val gradMatrix = Matrix()

    private var spinAnim: ValueAnimator? = null
    private var progAnim: ValueAnimator? = null

    fun updateState(
        stage: String,
        cleared: Int,
        total: Int,
        percent: Int,
        headline: String,
        planStatus: String,
        plannedBlocks: Int,
        running: Boolean,
        elapsedLabel: String = ""
    ) {
        stageBadge = stage
        isActiveRunning = running
        timerTag = elapsedLabel

        headlineText = when {
            total > 0 -> "$cleared / $total"
            stage == "WAITING" -> "LINKED"
            stage == "COMPLETE" -> "DONE ✓"
            else -> "READY"
        }

        subText = when (stage) {
            "STAGE 1" -> "STAGE 1"
            "STAGE 2" -> if (total > 0 && cleared == 0) "SOLVING..." else "STAGE 2 LIVE"
            "FINISHING" -> "HOLDING 45s"
            "COMPLETE" -> "ALL CLEAR"
            "WAITING" -> "WAITING FOR MATCH"
            else -> "ALPACA PRO 5.8"
        }

        planTag = if (planStatus.isNotEmpty() && total > 0) {
            if (planStatus == "FULL") "FULL $plannedBlocks/$total ✓" else "PARTIAL $plannedBlocks/$total"
        } else ""

        val clamped = percent.coerceIn(0, 100).toFloat()
        if (clamped != targetPercent) {
            val startVal = displayPercent
            targetPercent = clamped
            progAnim?.cancel()
            if (isWindowVis && visibility == VISIBLE) {
                progAnim = ValueAnimator.ofFloat(startVal, clamped).apply {
                    duration = 190L
                    addUpdateListener {
                        displayPercent = it.animatedValue as Float
                        invalidate()
                    }
                    start()
                }
            } else {
                displayPercent = clamped
            }
        }
        syncAnimLoop()
        if (isWindowVis && visibility == VISIBLE) invalidate()
    }

    private fun syncAnimLoop() {
        val shouldAnimate = isShown && isWindowVis && visibility == VISIBLE
        if (shouldAnimate) {
            if (spinAnim?.isRunning == true) return
            spinAnim = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 9000L
                repeatCount = ValueAnimator.INFINITE
                interpolator = LinearInterpolator()
                addUpdateListener {
                    phase = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        } else {
            stopAnimLoop()
        }
    }

    private fun stopAnimLoop() {
        spinAnim?.cancel()
        spinAnim = null
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        isWindowVis = (visibility == VISIBLE)
        syncAnimLoop()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility != VISIBLE) stopAnimLoop() else syncAnimLoop()
    }

    override fun onDetachedFromWindow() {
        isWindowVis = false
        stopAnimLoop()
        progAnim?.cancel()
        progAnim = null
        super.onDetachedFromWindow()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val screenMin = min(dm.widthPixels, dm.heightPixels).toFloat()
        val responsivePx = (screenMin * 0.54f).coerceIn(dp(186f), dp(228f)).toInt()
        val w = resolveSize(responsivePx, widthMeasureSpec)
        val h = resolveSize((responsivePx * 0.86f).toInt(), heightMeasureSpec)
        setMeasuredDimension(w, h)
    }

    private fun accentColor(): Int {
        return when {
            stageBadge == "COMPLETE" && !planTag.startsWith("PARTIAL") -> Color.parseColor("#059669")
            stageBadge == "FINISHING" || planTag.startsWith("PARTIAL") -> Color.parseColor("#D97706")
            planTag.startsWith("FULL") -> Color.parseColor("#059669")
            stageBadge == "STAGE 1" || stageBadge == "STAGE 2" || stageBadge == "WAITING" -> Color.parseColor("#0284C7")
            else -> Color.parseColor("#059669")
        }
    }

    private fun secondaryColor(): Int {
        return when {
            stageBadge == "FINISHING" || planTag.startsWith("PARTIAL") -> Color.parseColor("#F59E0B")
            else -> Color.parseColor("#0EA5E9")
        }
    }

    private fun drawOrbit3D(
        canvas: Canvas, cx: Float, cy: Float, radius: Float,
        tiltXDeg: Float, tiltZDeg: Float, spinRad: Double,
        color: Int, strokeDp: Float, drawFront: Boolean, nodeCount: Int
    ) {
        val tx = Math.toRadians(tiltXDeg.toDouble())
        val tz = Math.toRadians(tiltZDeg.toDouble())
        val cosTx = cos(tx); val sinTx = sin(tx)
        val cosTz = cos(tz); val sinTz = sin(tz)
        val focal = radius * 3.4

        for (i in 0..segs) {
            val a = (i.toDouble() / segs.toDouble()) * Math.PI * 2.0 + spinRad
            val x0 = radius * cos(a)
            val y0 = radius * sin(a)
            val y1 = y0 * cosTx
            val z1 = y0 * sinTx
            val x2 = x0 * cosTz - y1 * sinTz
            val y2 = x0 * sinTz + y1 * cosTz
            val persp = focal / (focal - z1)
            ringX[i] = cx + (x2 * persp).toFloat()
            ringY[i] = cy + (y2 * persp).toFloat()
            ringZ[i] = z1.toFloat()
        }

        ringPaint.color = color
        val baseStroke = dp(strokeDp)
        for (i in 0 until segs) {
            val zMid = (ringZ[i] + ringZ[i + 1]) * 0.5f
            if ((zMid >= 0f) != drawFront) continue
            val depthFrac = ((zMid / radius) + 1f) * 0.5f
            ringPaint.alpha = if (drawFront) (95f + depthFrac * 105f).toInt().coerceIn(70, 200)
                              else (24f + depthFrac * 42f).toInt().coerceIn(20, 70)
            ringPaint.strokeWidth = baseStroke * (0.65f + depthFrac * 0.55f)
            canvas.drawLine(ringX[i], ringY[i], ringX[i + 1], ringY[i + 1], ringPaint)
        }

        val step = segs / nodeCount.coerceAtLeast(1)
        for (n in 0 until nodeCount) {
            val idx = (n * step) % segs
            val zVal = ringZ[idx]
            if ((zVal >= 0f) != drawFront) continue
            val depthFrac = ((zVal / radius) + 1f) * 0.5f
            val nr = dp(2.1f + depthFrac * 2.6f)
            orbPaint.color = (color and 0x00FFFFFF) or ((55 + (depthFrac * 90f).toInt()) shl 24)
            canvas.drawCircle(ringX[idx], ringY[idx], nr * 1.9f, orbPaint)
            orbPaint.color = color
            orbPaint.alpha = (160 + (depthFrac * 95f).toInt()).coerceIn(130, 255)
            canvas.drawCircle(ringX[idx], ringY[idx], nr, orbPaint)
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat(); val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val cx = w * 0.5f; val cy = h * 0.50f
        val minDim = min(w, h)
        val orbitR = minDim * 0.45f
        val coreR = minDim * 0.34f
        val accent = accentColor()
        val secondary = secondaryColor()
        val speedMult = if (isActiveRunning) 1.8 else 0.9
        val spin = phase * Math.PI * 2.0 * speedMult

        if (width != cachedW || height != cachedH || accent != cachedAccent || isActiveRunning != cachedRunning) {
            cachedW = width; cachedH = height; cachedAccent = accent; cachedRunning = isActiveRunning
            cachedSweepShader = null
            glowPaint.shader = RadialGradient(
                cx, cy, orbitR * 1.05f,
                intArrayOf((accent and 0x00FFFFFF) or (0x20 shl 24), Color.TRANSPARENT),
                floatArrayOf(0.28f, 1.0f), Shader.TileMode.CLAMP
            )
            coreDiscPaint.shader = RadialGradient(
                cx - coreR * 0.25f, cy - coreR * 0.28f, coreR * 1.25f,
                intArrayOf(Color.WHITE, Color.parseColor("#F8FAFC"), Color.parseColor("#EDF2F7")),
                floatArrayOf(0f, 0.65f, 1.0f), Shader.TileMode.CLAMP
            )
        }
        canvas.drawCircle(cx, cy, orbitR * 1.05f, glowPaint)

        drawOrbit3D(canvas, cx, cy, orbitR * 0.96f, 68f, -22f, spin, accent, 1.4f, drawFront = false, nodeCount = 2)
        drawOrbit3D(canvas, cx, cy, orbitR * 0.90f, 64f, 34f, -spin * 1.2, secondary, 1.2f, drawFront = false, nodeCount = 1)

        // Clean White Elevated Sphere Core
        canvas.drawCircle(cx, cy, coreR, coreDiscPaint)
        coreSpecPaint.strokeWidth = dp(1.3f)
        coreSpecPaint.color = Color.parseColor("#DCE3EE")
        canvas.drawCircle(cx, cy, coreR, coreSpecPaint)

        // Crisp 270° Progress Ring
        val gaugeR = coreR - dp(8.5f)
        arcRect.set(cx - gaugeR, cy - gaugeR, cx + gaugeR, cy + gaugeR)
        val startDeg = 135f; val sweepTotal = 270f
        trackPaint.strokeWidth = dp(6.2f)
        canvas.drawArc(arcRect, startDeg, sweepTotal, false, trackPaint)

        val sweep = (displayPercent / 100f) * sweepTotal
        if (sweep > 0.5f) {
            val isFin = (stageBadge == "FINISHING")
            if (cachedSweepShader == null || isFin != cachedSweepFin) {
                cachedSweepFin = isFin
                val colors = if (isFin) {
                    intArrayOf(Color.parseColor("#F59E0B"), Color.parseColor("#FBBF24"), Color.parseColor("#10B981"), Color.parseColor("#F59E0B"))
                } else {
                    intArrayOf(Color.parseColor("#0284C7"), Color.parseColor("#10B981"), Color.parseColor("#34D399"), Color.parseColor("#0284C7"))
                }
                val sg = SweepGradient(cx, cy, colors, null)
                gradMatrix.setRotate(startDeg, cx, cy)
                sg.setLocalMatrix(gradMatrix)
                cachedSweepShader = sg
            }
            progressPaint.strokeWidth = dp(6.2f)
            progressPaint.shader = cachedSweepShader
            canvas.drawArc(arcRect, startDeg, sweep, false, progressPaint)
        }

        // Crisp High-Contrast Dark Ink Readout
        stageTextPaint.textSize = sp(8.5f)
        stageTextPaint.color = accent
        canvas.drawText(subText, cx, cy - dp(19f), stageTextPaint)

        mainTextPaint.textSize = if (headlineText.length > 8) sp(17.5f) else sp(21f)
        canvas.drawText(headlineText, cx, cy + dp(4f), mainTextPaint)

        val metric = if (timerTag.isNotEmpty()) "${displayPercent.toInt()}% • $timerTag" else "${displayPercent.toInt()}%"
        metricTextPaint.textSize = if (timerTag.isNotEmpty()) sp(10.5f) else sp(12f)
        metricTextPaint.color = if (displayPercent >= 99.5f) Color.parseColor("#059669") else Color.parseColor("#475569")
        canvas.drawText(metric, cx, cy + dp(20f), metricTextPaint)

        drawOrbit3D(canvas, cx, cy, orbitR * 0.90f, 64f, 34f, -spin * 1.2, secondary, 1.2f, drawFront = true, nodeCount = 1)
        drawOrbit3D(canvas, cx, cy, orbitR * 0.96f, 68f, -22f, spin, accent, 1.4f, drawFront = true, nodeCount = 2)

        if (planTag.isNotEmpty()) {
            val isFull = planTag.startsWith("FULL")
            pillTextPaint.textSize = sp(9.5f)
            val tw = pillTextPaint.measureText(planTag)
            val padX = dp(10f); val pillH = dp(19f)
            val py = cy + coreR - dp(8f)
            pillRect.set(cx - tw * 0.5f - padX, py, cx + tw * 0.5f + padX, py + pillH)
            pillBgPaint.color = if (isFull) Color.parseColor("#059669") else Color.parseColor("#D97706")
            canvas.drawRoundRect(pillRect, dp(9.5f), dp(9.5f), pillBgPaint)
            canvas.drawText(planTag, cx, py + dp(13f), pillTextPaint)
        }
    }
}
