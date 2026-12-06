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
 * Custom cyber-tactical Orbital Reactor HUD dial.
 * Renders 60-tick precision perimeter ring, animated radar scan sweep while active/solving,
 * smooth neon SweepGradient progress arc, glowing tip orb, and central live block readout.
 */
class OrbitalHudView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var stageBadge: String = "READY"
    private var headlineText: String = "READY"
    private var subText: String = "STANDBY"
    private var planTag: String = ""
    private var targetPercent: Float = 0f
    private var displayPercent: Float = 0f
    private var isActiveRunning: Boolean = false
    private var scanAngle: Float = 0f

    private val density = resources.displayMetrics.density
    private fun dp(v: Float): Float = v * density
    private fun sp(v: Float): Float = v * resources.displayMetrics.scaledDensity

    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = Color.parseColor("#1A2744")
    }
    private val innerRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#2A3B63")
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
    private val orbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val mainTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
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
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }

    private val arcRect = RectF()
    private val scanRect = RectF()
    private val pillRect = RectF()
    private val gradMatrix = Matrix()

    private var scanAnim: ValueAnimator? = null
    private var progAnim: ValueAnimator? = null

    fun updateState(
        stage: String,
        cleared: Int,
        total: Int,
        percent: Int,
        headline: String,
        planStatus: String,
        plannedBlocks: Int,
        running: Boolean
    ) {
        stageBadge = stage
        isActiveRunning = running

        headlineText = when {
            total > 0 -> "$cleared / $total"
            stage == "WAITING" -> "LIVE"
            stage == "COMPLETE" -> "DONE ✓"
            else -> headline.take(12).uppercase()
        }

        subText = when (stage) {
            "STAGE 1" -> "STAGE 1 • CLEARING"
            "STAGE 2" -> if (total > 0 && cleared == 0) "STAGE 2 • 4-WAVE SOLVE" else "STAGE 2 • CLEARING"
            "FINISHING" -> "HOLDING 45.22s"
            "COMPLETE" -> "MATCH COMPLETE"
            "WAITING" -> "LISTENING WEPLAY"
            else -> "REACTOR STANDBY"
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
            progAnim = ValueAnimator.ofFloat(startVal, clamped).apply {
                duration = 220L
                addUpdateListener {
                    displayPercent = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }

        val shouldSpin = running || stage == "WAITING" || stage == "FINISHING"
        if (shouldSpin) startScanAnimation() else stopScanAnimation()
        invalidate()
    }

    private fun startScanAnimation() {
        if (scanAnim?.isRunning == true) return
        scanAnim = ValueAnimator.ofFloat(0f, 360f).apply {
            duration = 2400L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                scanAngle = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun stopScanAnimation() {
        scanAnim?.cancel()
        scanAnim = null
    }

    override fun onDetachedFromWindow() {
        stopScanAnimation()
        progAnim?.cancel()
        progAnim = null
        super.onDetachedFromWindow()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val desired = dp(208f).toInt()
        val w = resolveSize(desired, widthMeasureSpec)
        val h = resolveSize(desired, heightMeasureSpec)
        val size = min(w, h)
        setMeasuredDimension(size, size)
    }

    private fun primaryAccentColor(): Int {
        return when {
            stageBadge == "COMPLETE" -> Color.parseColor("#10B981")
            stageBadge == "FINISHING" -> Color.parseColor("#F59E0B")
            planTag.startsWith("FULL") -> Color.parseColor("#10B981")
            planTag.startsWith("PARTIAL") -> Color.parseColor("#F59E0B")
            stageBadge == "STAGE 1" || stageBadge == "STAGE 2" -> Color.parseColor("#6366F1")
            stageBadge == "WAITING" -> Color.parseColor("#0EA5E9")
            else -> Color.parseColor("#38BDF8")
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width * 0.5f
        val cy = height * 0.5f
        val minDim = min(width, height).toFloat()
        val outerR = minDim * 0.46f
        val arcR = minDim * 0.375f
        val innerR = minDim * 0.305f
        val accent = primaryAccentColor()

        // 1. Ambient Core Radial Glow
        val glowAlpha = if (isActiveRunning || stageBadge == "COMPLETE") 0x42 else 0x22
        val glowCenter = (accent and 0x00FFFFFF) or (glowAlpha shl 24)
        glowPaint.shader = RadialGradient(
            cx, cy, outerR,
            intArrayOf(glowCenter, Color.TRANSPARENT),
            floatArrayOf(0.18f, 1.0f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, outerR, glowPaint)

        // 2. 60-Tick Precision Perimeter Radar Ring
        for (i in 0 until 60) {
            val deg = i * 6f - 90f
            val rad = Math.toRadians(deg.toDouble())
            val isMajor = (i % 5 == 0)
            val tickLen = if (isMajor) dp(7f) else dp(3.5f)
            val lit = (i / 60f) * 100f <= displayPercent && displayPercent > 0f
            tickPaint.strokeWidth = if (isMajor) dp(1.8f) else dp(1.1f)
            tickPaint.color = when {
                lit -> accent
                isMajor -> Color.parseColor("#3B4F7A")
                else -> Color.parseColor("#1E2C4D")
            }
            val r1 = outerR - tickLen
            val r2 = outerR
            canvas.drawLine(
                cx + (r1 * cos(rad)).toFloat(),
                cy + (r1 * sin(rad)).toFloat(),
                cx + (r2 * cos(rad)).toFloat(),
                cy + (r2 * sin(rad)).toFloat(),
                tickPaint
            )
        }

        // 3. Base Circular Track & Inner Telemetry Ring
        trackPaint.strokeWidth = dp(10.5f)
        arcRect.set(cx - arcR, cy - arcR, cx + arcR, cy + arcR)
        canvas.drawArc(arcRect, 0f, 360f, false, trackPaint)

        innerRingPaint.strokeWidth = dp(1.2f)
        canvas.drawCircle(cx, cy, innerR, innerRingPaint)

        // 4. Rotating Orbital Scan Sweep (while listening, solving, or holding 45s)
        if (isActiveRunning || stageBadge == "WAITING" || stageBadge == "FINISHING") {
            val scanR = innerR - dp(5f)
            scanRect.set(cx - scanR, cy - scanR, cx + scanR, cy + scanR)
            scanPaint.strokeWidth = dp(2.4f)
            scanPaint.color = (accent and 0x00FFFFFF) or (0xAA shl 24)
            canvas.drawArc(scanRect, scanAngle - 90f, 75f, false, scanPaint)
            scanPaint.color = (accent and 0x00FFFFFF) or (0x44 shl 24)
            canvas.drawArc(scanRect, scanAngle + 90f, 55f, false, scanPaint)
        }

        // 5. Neon Gradient Progress Arc + Glowing Leading Orb
        val sweep = (displayPercent / 100f) * 360f
        if (sweep > 0.5f) {
            progressPaint.strokeWidth = dp(10.5f)
            val gradColors = when {
                stageBadge == "FINISHING" -> intArrayOf(
                    Color.parseColor("#F59E0B"),
                    Color.parseColor("#FBBF24"),
                    Color.parseColor("#10B981"),
                    Color.parseColor("#F59E0B")
                )
                stageBadge == "COMPLETE" || planTag.startsWith("FULL") -> intArrayOf(
                    Color.parseColor("#0EA5E9"),
                    Color.parseColor("#10B981"),
                    Color.parseColor("#34D399"),
                    Color.parseColor("#0EA5E9")
                )
                else -> intArrayOf(
                    Color.parseColor("#6366F1"),
                    Color.parseColor("#0EA5E9"),
                    Color.parseColor("#34D399"),
                    Color.parseColor("#6366F1")
                )
            }
            val sg = SweepGradient(cx, cy, gradColors, null)
            gradMatrix.setRotate(-90f, cx, cy)
            sg.setLocalMatrix(gradMatrix)
            progressPaint.shader = sg
            canvas.drawArc(arcRect, -90f, sweep, false, progressPaint)

            // Glowing leading tip orb
            val tipRad = Math.toRadians((sweep - 90f).toDouble())
            val tipX = cx + (arcR * cos(tipRad)).toFloat()
            val tipY = cy + (arcR * sin(tipRad)).toFloat()
            orbPaint.color = (accent and 0x00FFFFFF) or (0x66 shl 24)
            canvas.drawCircle(tipX, tipY, dp(9f), orbPaint)
            orbPaint.color = Color.WHITE
            canvas.drawCircle(tipX, tipY, dp(4f), orbPaint)
        }

        // 6. Central Telemetry Typography
        stageTextPaint.textSize = sp(9.5f)
        stageTextPaint.color = accent
        canvas.drawText(subText, cx, cy - dp(24f), stageTextPaint)

        mainTextPaint.textSize = if (headlineText.length > 9) sp(18.5f) else sp(23f)
        canvas.drawText(headlineText, cx, cy + dp(4f), mainTextPaint)

        pctTextPaint.textSize = sp(13.5f)
        pctTextPaint.color = if (displayPercent >= 99.5f) Color.parseColor("#34D399") else Color.parseColor("#94A3B8")
        val pctLabel = "${displayPercent.toInt()}%"
        canvas.drawText(pctLabel, cx, cy + dp(23f), pctTextPaint)

        // 7. Live FULL / PARTIAL Pill inside lower arc when Stage 2 plan is locked
        if (planTag.isNotEmpty()) {
            val isFull = planTag.startsWith("FULL")
            pillTextPaint.textSize = sp(9.5f)
            val tw = pillTextPaint.measureText(planTag)
            val padX = dp(9f)
            val pillH = dp(18f)
            val py = cy + dp(31f)
            pillRect.set(cx - tw * 0.5f - padX, py, cx + tw * 0.5f + padX, py + pillH)
            pillBgPaint.color = if (isFull) Color.parseColor("#059669") else Color.parseColor("#D97706")
            canvas.drawRoundRect(pillRect, dp(9f), dp(9f), pillBgPaint)
            canvas.drawText(planTag, cx, py + dp(12.5f), pillTextPaint)
        }
    }
}
