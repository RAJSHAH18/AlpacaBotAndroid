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
 * Next-Gen 3D Kinetic Reactor Tachometer HUD.
 * Features metallic 3D inner depth ring, dual counter-rotating orbital reticles,
 * smooth roll-up progress transitions, live timer readout, and ZERO allocations in onDraw().
 */
class OrbitalHudView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var stageBadge: String = "READY"
    private var headlineText: String = "STANDBY"
    private var subText: String = "APEX 5.0 KINETIC"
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
    private val bezelFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#CC070C14")
    }
    private val bezelStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dm.density * 1.1f
    }
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = Color.parseColor("#162130")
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
    private val outerScanRect = RectF()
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
            else -> "APEX 5.0 KINETIC"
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
            duration = 2200L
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
        val responsivePx = (screenMin * 0.46f).coerceIn(dp(162f), dp(198f)).toInt()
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
        val outerR = minDim * 0.465f
        val arcR = minDim * 0.39f
        val innerR = minDim * 0.31f
        val accent = accentColor()
        val startDeg = 135f
        val sweepTotal = 270f

        // 1. Cached Ambient Reactor Glow
        val glowAlpha = if (isActiveRunning || stageBadge == "COMPLETE") 0x42 else 0x1E
        val sizeChanged = (width != cachedW || height != cachedH)
        if (sizeChanged || accent != cachedGlowAccent || glowAlpha != cachedGlowAlpha) {
            cachedW = width
            cachedH = height
            cachedGlowAccent = accent
            cachedGlowAlpha = glowAlpha
            glowPaint.shader = RadialGradient(
                cx, cy, outerR.coerceAtLeast(1f),
                intArrayOf((accent and 0x00FFFFFF) or (glowAlpha shl 24), Color.TRANSPARENT),
                floatArrayOf(0.18f, 1.0f),
                Shader.TileMode.CLAMP
            )
            cachedSweepShader = null
        }
        canvas.drawCircle(cx, cy, outerR, glowPaint)

        // 2. 3D Recessed Inner Core Bezel (depth disc + top specular highlight ring)
        val coreR = innerR - dp(4f)
        canvas.drawCircle(cx, cy, coreR, bezelFillPaint)
        bezelStrokePaint.color = (accent and 0x00FFFFFF) or (0x44 shl 24)
        canvas.drawCircle(cx, cy, coreR, bezelStrokePaint)

        // 3. 45-Tick 270-Degree Tachometer Perimeter
        val tickCount = 45
        for (i in 0..tickCount) {
            val frac = i.toFloat() / tickCount.toFloat()
            val deg = startDeg + frac * sweepTotal
            val rad = Math.toRadians(deg.toDouble())
            val isMajor = (i % 5 == 0)
            val tickLen = if (isMajor) dp(6.8f) else dp(3.3f)
            val lit = frac * 100f <= displayPercent && displayPercent > 0f
            tickPaint.strokeWidth = if (isMajor) dp(1.85f) else dp(1.0f)
            tickPaint.color = when {
                lit -> accent
                isMajor -> Color.parseColor("#384960")
                else -> Color.parseColor("#1C2737")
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

        // 4. Base 270° Arc Track
        trackPaint.strokeWidth = dp(9.5f)
        arcRect.set(cx - arcR, cy - arcR, cx + arcR, cy + arcR)
        canvas.drawArc(arcRect, startDeg, sweepTotal, false, trackPaint)

        // 5. Dual Counter-Rotating 3D Orbital Reticles when Active
        if (isActiveRunning || stageBadge == "WAITING" || stageBadge == "FINISHING") {
            innerArcRect.set(cx - innerR, cy - innerR, cx + innerR, cy + innerR)
            scanPaint.strokeWidth = dp(2.1f)
            val rotStart1 = startDeg + phase * (sweepTotal - 58f)
            scanPaint.color = (accent and 0x00FFFFFF) or (0xCC shl 24)
            canvas.drawArc(innerArcRect, rotStart1, 58f, false, scanPaint)

            val outerScanR = arcR + dp(7.5f)
            outerScanRect.set(cx - outerScanR, cy - outerScanR, cx + outerScanR, cy + outerScanR)
            scanPaint.strokeWidth = dp(1.4f)
            val rotStart2 = startDeg + (1f - phase) * (sweepTotal - 40f)
            scanPaint.color = (Color.parseColor("#00D4FF") and 0x00FFFFFF) or (0x88 shl 24)
            canvas.drawArc(outerScanRect, rotStart2, 40f, false, scanPaint)
        }

        // 6. Cached SweepGradient Progress Arc + Glowing Leading Orb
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
            orbPaint.color = (accent and 0x00FFFFFF) or (0x77 shl 24)
            canvas.drawCircle(tipX, tipY, dp(9.5f), orbPaint)
            orbPaint.color = Color.WHITE
            canvas.drawCircle(tipX, tipY, dp(4.0f), orbPaint)
        }

        // 7. Central Readout (Stage + Blocks + Live Timer or Percent)
        stageTextPaint.textSize = sp(8.8f)
        stageTextPaint.color = accent
        canvas.drawText(subText, cx, cy - dp(21f), stageTextPaint)

        mainTextPaint.textSize = if (headlineText.length > 8) sp(18.5f) else sp(22.5f)
        canvas.drawText(headlineText, cx, cy + dp(4f), mainTextPaint)

        val lowerMetric = if (timerTag.isNotEmpty()) {
            "${displayPercent.toInt()}% • $timerTag"
        } else {
            "${displayPercent.toInt()}%"
        }
        pctTextPaint.textSize = if (timerTag.isNotEmpty()) sp(11.2f) else sp(12.5f)
        pctTextPaint.color = if (displayPercent >= 99.5f) Color.parseColor("#00F5A0") else Color.parseColor("#9BA8BA")
        canvas.drawText(lowerMetric, cx, cy + dp(21f), pctTextPaint)

        // 8. Live FULL / PARTIAL Pill OR Animated Harmonic Pulse Wave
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
            val amp = if (isActiveRunning) dp(5.5f) else dp(1.8f)
            val steps = 28
            for (s in 0..steps) {
                val u = s.toFloat() / steps.toFloat()
                val x = cx - waveW * 0.5f + u * waveW
                val env = sin(u * Math.PI).toFloat()
                val y = baseY + sin((u * 4.0 + phase * 2.0) * Math.PI).toFloat() * amp * env
                if (s == 0) wavePath.moveTo(x, y) else wavePath.lineTo(x, y)
            }
            wavePaint.strokeWidth = dp(2.1f)
            wavePaint.color = (accent and 0x00FFFFFF) or (if (isActiveRunning) 0xE6 shl 24 else 0x55 shl 24)
            canvas.drawPath(wavePath, wavePaint)
        }
    }
}
