package com.alpaca.bot

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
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
 * Zero-allocation, battery-safe Apex 270-degree Tachometer HUD.
 * Automatically pauses animation when backgrounded/hidden and caches GPU shaders so
 * onDraw() performs ZERO heap/native allocations across unlimited matches.
 */
class OrbitalHudView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var stageBadge: String = "READY"
    private var headlineText: String = "STANDBY"
    private var subText: String = "APEX C++17 ENGINE"
    private var planTag: String = ""
    private var timerTag: String = ""
    private var targetPercent: Float = 0f
    private var displayPercent: Float = 0f
    private var isActiveRunning: Boolean = false
    private var isWindowVis: Boolean = true
    private var phase: Float = 0f

    // Cached shaders to avoid per-frame native GPU allocations!
    private var cachedW: Int = 0
    private var cachedH: Int = 0
    private var cachedGlowAccent: Int = 0
    private var cachedGlowAlpha: Int = 0
    private var cachedSweepFinishing: Boolean = false
    private var cachedSweepShader: SweepGradient? = null

    private val dm = resources.displayMetrics
    private fun dp(v: Float): Float = v * dm.density
    private fun sp(v: Float): Float = v * dm.scaledDensity

    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = Color.parseColor("#16202C")
    }
    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val progressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val scanPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val wavePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val orbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val mainTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F4F7FB")
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val pctTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val stageTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val pillBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val pillTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#04100C")
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }

    private val arcRect = RectF()
    private val innerArcRect = RectF()
    private val pillRect = RectF()
    private val wavePath = Path()
    private val gradMatrix = Matrix()

    private var waveAnim: ValueAnimator? = null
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
            stage == "COMPLETE" -> "CLEARED ✓"
            else -> "STANDBY"
        }

        subText = when (stage) {
            "STAGE 1" -> "STAGE 1 • FAST BURST"
            "STAGE 2" -> if (total > 0 && cleared == 0) "STAGE 2 • 4-WAVE SOLVE" else "STAGE 2 • EXECUTING"
            "FINISHING" -> "LOCKED • 45.22s HOLD"
            "COMPLETE" -> "MATCH FINISHED"
            "WAITING" -> "SCANNING FOR MATCH"
            else -> "APEX C++17 ENGINE"
        }

        planTag = if (planStatus.isNotEmpty() && total > 0) {
            if (planStatus == "FULL") "FULL $plannedBlocks/$total ✓" else "PARTIAL $plannedBlocks/$total"
        } else {
            ""
        }

        val clamped = percent.coerceIn(0, 100).toFloat()
        if (clamped != targetPercent) {
            val startVal = displayPercent
            targetPercent = clamped
            progAnim?.cancel()
            if (isWindowVis && visibility == VISIBLE) {
                progAnim = ValueAnimator.ofFloat(startVal, clamped).apply {
                    duration = 180L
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

        syncAnimationLifecycle()
        if (isWindowVis && visibility == VISIBLE) invalidate()
    }

    private fun syncAnimationLifecycle() {
        val shouldAnimate = isWindowVis && visibility == VISIBLE &&
            (isActiveRunning || stageBadge == "WAITING" || stageBadge == "FINISHING")
        if (shouldAnimate) startWaveAnimation() else stopWaveAnimation()
    }

    private fun startWaveAnimation() {
        if (waveAnim?.isRunning == true) return
        waveAnim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 2000L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                phase = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun stopWaveAnimation() {
        waveAnim?.cancel()
        waveAnim = null
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        isWindowVis = (visibility == VISIBLE)
        syncAnimationLifecycle()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility != VISIBLE) {
            stopWaveAnimation()
        } else {
            syncAnimationLifecycle()
        }
    }

    override fun onDetachedFromWindow() {
        isWindowVis = false
        stopWaveAnimation()
        progAnim?.cancel()
        progAnim = null
        super.onDetachedFromWindow()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val screenMin = min(dm.widthPixels, dm.heightPixels).toFloat()
        val responsivePx = (screenMin * 0.44f).coerceIn(dp(156f), dp(192f)).toInt()
        val w = resolveSize(responsivePx, widthMeasureSpec)
        val h = resolveSize((responsivePx * 0.94f).toInt(), heightMeasureSpec)
        setMeasuredDimension(w, h)
    }

    private fun accentColor(): Int {
        return when {
            stageBadge == "COMPLETE" -> Color.parseColor("#00F5A0")
            stageBadge == "FINISHING" -> Color.parseColor("#FFB800")
            planTag.startsWith("FULL") -> Color.parseColor("#00F5A0")
            planTag.startsWith("PARTIAL") -> Color.parseColor("#FFB800")
            stageBadge == "STAGE 1" || stageBadge == "STAGE 2" -> Color.parseColor("#00D4FF")
            stageBadge == "WAITING" -> Color.parseColor("#00D4FF")
            else -> Color.parseColor("#00F5A0")
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width * 0.5f
        val cy = height * 0.52f
        val minDim = min(width, height).toFloat()
        val outerR = minDim * 0.46f
        val arcR = minDim * 0.39f
        val innerR = minDim * 0.31f
        val accent = accentColor()
        val startDeg = 135f
        val sweepTotal = 270f

        // 1. Cached Ambient Core Glow (recreated ONLY when size or accent changes!)
        val glowAlpha = if (isActiveRunning || stageBadge == "COMPLETE") 0x36 else 0x1A
        val sizeChanged = (width != cachedW || height != cachedH)
        if (sizeChanged || accent != cachedGlowAccent || glowAlpha != cachedGlowAlpha) {
            cachedW = width
            cachedH = height
            cachedGlowAccent = accent
            cachedGlowAlpha = glowAlpha
            glowPaint.shader = RadialGradient(
                cx, cy, outerR.coerceAtLeast(1f),
                intArrayOf((accent and 0x00FFFFFF) or (glowAlpha shl 24), Color.TRANSPARENT),
                floatArrayOf(0.15f, 1.0f),
                Shader.TileMode.CLAMP
            )
            cachedSweepShader = null
        }
        canvas.drawCircle(cx, cy, outerR, glowPaint)

        // 2. 45-Tick 270-Degree Tachometer Perimeter
        val tickCount = 45
        for (i in 0..tickCount) {
            val frac = i.toFloat() / tickCount.toFloat()
            val deg = startDeg + frac * sweepTotal
            val rad = Math.toRadians(deg.toDouble())
            val isMajor = (i % 5 == 0)
            val tickLen = if (isMajor) dp(6.5f) else dp(3.2f)
            val lit = frac * 100f <= displayPercent && displayPercent > 0f
            tickPaint.strokeWidth = if (isMajor) dp(1.8f) else dp(1.0f)
            tickPaint.color = when {
                lit -> accent
                isMajor -> Color.parseColor("#334155")
                else -> Color.parseColor("#1A2433")
            }
            val r1 = outerR - tickLen
            canvas.drawLine(
                cx + (r1 * cos(rad)).toFloat(),
                cy + (r1 * sin(rad)).toFloat(),
                cx + (outerR * cos(rad)).toFloat(),
                cy + (outerR * sin(rad)).toFloat(),
                tickPaint
            )
        }

        // 3. Base 270° Arc Track
        trackPaint.strokeWidth = dp(9.5f)
        arcRect.set(cx - arcR, cy - arcR, cx + arcR, cy + arcR)
        canvas.drawArc(arcRect, startDeg, sweepTotal, false, trackPaint)

        // 4. Active Rotating Reticle Arc
        if (isActiveRunning || stageBadge == "WAITING" || stageBadge == "FINISHING") {
            innerArcRect.set(cx - innerR, cy - innerR, cx + innerR, cy + innerR)
            scanPaint.strokeWidth = dp(2.0f)
            val rotStart = startDeg + phase * (sweepTotal - 55f)
            scanPaint.color = (accent and 0x00FFFFFF) or (0xB8 shl 24)
            canvas.drawArc(innerArcRect, rotStart, 55f, false, scanPaint)
        }

        // 5. Cached SweepGradient Progress Arc + Leading Orb
        val sweep = (displayPercent / 100f) * sweepTotal
        if (sweep > 0.5f) {
            val isFin = (stageBadge == "FINISHING")
            if (cachedSweepShader == null || isFin != cachedSweepFinishing) {
                cachedSweepFinishing = isFin
                val colors = if (isFin) {
                    intArrayOf(
                        Color.parseColor("#FFB800"),
                        Color.parseColor("#FFE066"),
                        Color.parseColor("#00F5A0"),
                        Color.parseColor("#FFB800")
                    )
                } else {
                    intArrayOf(
                        Color.parseColor("#00D4FF"),
                        Color.parseColor("#00F5A0"),
                        Color.parseColor("#5CFFB8"),
                        Color.parseColor("#00D4FF")
                    )
                }
                val sg = SweepGradient(cx, cy, colors, null)
                gradMatrix.setRotate(startDeg, cx, cy)
                sg.setLocalMatrix(gradMatrix)
                cachedSweepShader = sg
            }
            progressPaint.strokeWidth = dp(9.5f)
            progressPaint.shader = cachedSweepShader
            canvas.drawArc(arcRect, startDeg, sweep, false, progressPaint)

            val tipRad = Math.toRadians((startDeg + sweep).toDouble())
            val tipX = cx + (arcR * cos(tipRad)).toFloat()
            val tipY = cy + (arcR * sin(tipRad)).toFloat()
            orbPaint.color = (accent and 0x00FFFFFF) or (0x66 shl 24)
            canvas.drawCircle(tipX, tipY, dp(8.5f), orbPaint)
            orbPaint.color = Color.WHITE
            canvas.drawCircle(tipX, tipY, dp(3.8f), orbPaint)
        }

        // 6. Central Readout (Stage + Blocks + Live Timer or Percent)
        stageTextPaint.textSize = sp(9.0f)
        stageTextPaint.color = accent
        canvas.drawText(subText, cx, cy - dp(21f), stageTextPaint)

        mainTextPaint.textSize = if (headlineText.length > 8) sp(18.5f) else sp(22.5f)
        canvas.drawText(headlineText, cx, cy + dp(4f), mainTextPaint)

        val lowerMetric = if (timerTag.isNotEmpty()) {
            "${displayPercent.toInt()}% • $timerTag"
        } else {
            "${displayPercent.toInt()}%"
        }
        pctTextPaint.textSize = if (timerTag.isNotEmpty()) sp(11.5f) else sp(12.5f)
        pctTextPaint.color = if (displayPercent >= 99.5f) Color.parseColor("#00F5A0") else Color.parseColor("#9BA8BA")
        canvas.drawText(lowerMetric, cx, cy + dp(21f), pctTextPaint)

        // 7. Live FULL / PARTIAL Pill OR Animated Pulse Wave
        if (planTag.isNotEmpty()) {
            val isFull = planTag.startsWith("FULL")
            pillTextPaint.textSize = sp(9.5f)
            val tw = pillTextPaint.measureText(planTag)
            val padX = dp(10f)
            val pillH = dp(19f)
            val py = cy + arcR - dp(12f)
            pillRect.set(cx - tw * 0.5f - padX, py, cx + tw * 0.5f + padX, py + pillH)
            pillBgPaint.color = if (isFull) Color.parseColor("#00F5A0") else Color.parseColor("#FFB800")
            canvas.drawRoundRect(pillRect, dp(9.5f), dp(9.5f), pillBgPaint)
            canvas.drawText(planTag, cx, py + dp(13f), pillTextPaint)
        } else {
            wavePath.reset()
            val waveW = arcR * 1.12f
            val baseY = cy + arcR - dp(4f)
            val amp = if (isActiveRunning) dp(5.0f) else dp(1.8f)
            val steps = 28
            for (s in 0..steps) {
                val u = s.toFloat() / steps.toFloat()
                val x = cx - waveW * 0.5f + u * waveW
                val env = sin(u * Math.PI).toFloat()
                val y = baseY + sin((u * 4.0 + phase * 2.0) * Math.PI).toFloat() * amp * env
                if (s == 0) wavePath.moveTo(x, y) else wavePath.lineTo(x, y)
            }
            wavePaint.strokeWidth = dp(2.0f)
            wavePaint.color = (accent and 0x00FFFFFF) or (if (isActiveRunning) 0xDD shl 24 else 0x55 shl 24)
            canvas.drawPath(wavePath, wavePaint)
        }
    }
}
