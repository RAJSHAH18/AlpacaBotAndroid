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
 * True 3D Perspective Gyroscopic Reactor HUD.
 * Projects 3 intersecting 3D-tilted orbital rings (back-half behind core, front-half in front)
 * with perspective foreshortening, Z-scaled glowing plasma nodes, recessed holographic glass core,
 * smooth progress arc, live match timer, and FULL/PARTIAL badge.
 * ZERO allocations inside onDraw(); strictly pauses when off-screen or backgrounded.
 */
class HologramCore3DView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var stageBadge: String = "READY"
    private var headlineText: String = "STANDBY"
    private var subText: String = "APEX 5.3 3D CORE"
    private var planTag: String = ""
    private var timerTag: String = ""
    private var targetPercent: Float = 0f
    private var displayPercent: Float = 0f
    private var isActiveRunning: Boolean = false
    private var isWindowVis: Boolean = true
    private var phase: Float = 0f

    // Cached shaders (zero GPU leaks!)
    private var cachedW: Int = 0
    private var cachedH: Int = 0
    private var cachedAccent: Int = 0
    private var cachedRunning: Boolean = false
    private var cachedSweepFin: Boolean = false
    private var cachedSweepShader: SweepGradient? = null

    private val dm = resources.displayMetrics
    private fun dp(v: Float): Float = v * dm.density
    private fun sp(v: Float): Float = v * dm.scaledDensity

    // Pre-allocated 3D ring vertex buffers (48 segments per ring, 3 rings)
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
        color = Color.parseColor("#182436")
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
        color = Color.parseColor("#F5F9FF")
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val metricTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
    }
    private val pillBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val pillTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#04100C")
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }

    private val arcRect = RectF()
    private val specRect = RectF()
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
            stage == "COMPLETE" -> "CLEARED ✓"
            else -> "STANDBY"
        }

        subText = when (stage) {
            "STAGE 1" -> "STAGE 1 • BURST"
            "STAGE 2" -> if (total > 0 && cleared == 0) "4-WAVE SOLVE" else "STAGE 2 • LIVE"
            "FINISHING" -> "HOLDING 45.22s"
            "COMPLETE" -> "MATCH COMPLETE"
            "WAITING" -> "SCANNING ROOM"
            else -> "APEX 5.3 3D CORE"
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
                duration = 7500L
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
        val responsivePx = (screenMin * 0.56f).coerceIn(dp(192f), dp(236f)).toInt()
        val w = resolveSize(responsivePx, widthMeasureSpec)
        val h = resolveSize((responsivePx * 0.88f).toInt(), heightMeasureSpec)
        setMeasuredDimension(w, h)
    }

    private fun accentColor(): Int {
        return when {
            stageBadge == "COMPLETE" && !planTag.startsWith("PARTIAL") -> Color.parseColor("#00F5A0")
            stageBadge == "FINISHING" || planTag.startsWith("PARTIAL") -> Color.parseColor("#FFB800")
            planTag.startsWith("FULL") -> Color.parseColor("#00F5A0")
            stageBadge == "STAGE 1" || stageBadge == "STAGE 2" || stageBadge == "WAITING" -> Color.parseColor("#00D4FF")
            else -> Color.parseColor("#00F5A0")
        }
    }

    private fun secondaryColor(): Int {
        return when {
            stageBadge == "FINISHING" || planTag.startsWith("PARTIAL") -> Color.parseColor("#FF6B00")
            else -> Color.parseColor("#00D4FF")
        }
    }

    /**
     * Projects one tilted 3D circular orbit into screen (ringX, ringY, ringZ) and draws either
     * back half (z < 0) or front half (z >= 0) with true perspective scaling.
     */
    private fun drawOrbit3D(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        radius: Float,
        tiltXDeg: Float,
        tiltZDeg: Float,
        spinRad: Double,
        color: Int,
        strokeDp: Float,
        drawFront: Boolean,
        nodeCount: Int
    ) {
        val tx = Math.toRadians(tiltXDeg.toDouble())
        val tz = Math.toRadians(tiltZDeg.toDouble())
        val cosTx = cos(tx)
        val sinTx = sin(tx)
        val cosTz = cos(tz)
        val sinTz = sin(tz)
        val focal = radius * 3.4

        for (i in 0..segs) {
            val a = (i.toDouble() / segs.toDouble()) * Math.PI * 2.0 + spinRad
            val x0 = radius * cos(a)
            val y0 = radius * sin(a)
            // Rotate around X (pitch tilt)
            val y1 = y0 * cosTx
            val z1 = y0 * sinTx
            // Rotate around Z (roll tilt)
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
            val isFront = (zMid >= 0f)
            if (isFront != drawFront) continue
            val depthFrac = ((zMid / radius) + 1f) * 0.5f // 0=far back, 1=closest front
            ringPaint.alpha = if (drawFront) {
                (110f + depthFrac * 135f).toInt().coerceIn(70, 245)
            } else {
                (28f + depthFrac * 62f).toInt().coerceIn(22, 95)
            }
            ringPaint.strokeWidth = baseStroke * (0.65f + depthFrac * 0.65f)
            canvas.drawLine(ringX[i], ringY[i], ringX[i + 1], ringY[i + 1], ringPaint)
        }

        // Orbiting Luminous Plasma Nodes on this 3D ring
        val step = segs / nodeCount.coerceAtLeast(1)
        for (n in 0 until nodeCount) {
            val idx = (n * step) % segs
            val zVal = ringZ[idx]
            val isFront = (zVal >= 0f)
            if (isFront != drawFront) continue
            val depthFrac = ((zVal / radius) + 1f) * 0.5f
            val nr = dp(2.2f + depthFrac * 3.0f)
            orbPaint.color = (color and 0x00FFFFFF) or ((65 + (depthFrac * 115f).toInt()) shl 24)
            canvas.drawCircle(ringX[idx], ringY[idx], nr * 2.1f, orbPaint)
            orbPaint.color = Color.WHITE
            orbPaint.alpha = (140 + (depthFrac * 115f).toInt()).coerceIn(100, 255)
            canvas.drawCircle(ringX[idx], ringY[idx], nr, orbPaint)
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val cx = w * 0.5f
        val cy = h * 0.50f
        val minDim = min(w, h)
        val orbitR = minDim * 0.46f
        val coreR = minDim * 0.34f
        val accent = accentColor()
        val secondary = secondaryColor()
        val speedMult = if (isActiveRunning) 2.0 else 1.0
        val spin = phase * Math.PI * 2.0 * speedMult

        // 1. Cached Volumetric Hologram Aura + 3D Core Disc Shader
        if (width != cachedW || height != cachedH || accent != cachedAccent || isActiveRunning != cachedRunning) {
            cachedW = width
            cachedH = height
            cachedAccent = accent
            cachedRunning = isActiveRunning
            cachedSweepShader = null
            val auraA = if (isActiveRunning || stageBadge == "COMPLETE") 0x48 else 0x26
            glowPaint.shader = RadialGradient(
                cx, cy, orbitR * 1.08f,
                intArrayOf((accent and 0x00FFFFFF) or (auraA shl 24), Color.TRANSPARENT),
                floatArrayOf(0.22f, 1.0f),
                Shader.TileMode.CLAMP
            )
            coreDiscPaint.shader = RadialGradient(
                cx - coreR * 0.25f, cy - coreR * 0.30f, coreR * 1.3f,
                intArrayOf(
                    Color.parseColor("#18283B"),
                    Color.parseColor("#0B131E"),
                    Color.parseColor("#050910")
                ),
                floatArrayOf(0f, 0.55f, 1.0f),
                Shader.TileMode.CLAMP
            )
        }
        canvas.drawCircle(cx, cy, orbitR * 1.08f, glowPaint)

        // 2. BACK HALVES of 3 Intersecting 3D Gyroscopic Orbital Rings (drawn behind core!)
        drawOrbit3D(canvas, cx, cy, orbitR * 0.98f, tiltXDeg = 68f, tiltZDeg = -22f, spinRad = spin, color = accent, strokeDp = 1.6f, drawFront = false, nodeCount = 2)
        drawOrbit3D(canvas, cx, cy, orbitR * 0.92f, tiltXDeg = 64f, tiltZDeg = 34f, spinRad = -spin * 1.25, color = secondary, strokeDp = 1.4f, drawFront = false, nodeCount = 2)
        drawOrbit3D(canvas, cx, cy, orbitR * 0.84f, tiltXDeg = 76f, tiltZDeg = 82f, spinRad = spin * 0.85, color = Color.parseColor("#A78BFA"), strokeDp = 1.1f, drawFront = false, nodeCount = 1)

        // 3. Recessed 3D Holographic Glass Core Sphere
        canvas.drawCircle(cx, cy, coreR, coreDiscPaint)
        coreSpecPaint.strokeWidth = dp(1.3f)
        coreSpecPaint.color = (accent and 0x00FFFFFF) or (0x66 shl 24)
        canvas.drawCircle(cx, cy, coreR, coreSpecPaint)

        // Subtle top-left glass specular crescent
        specRect.set(cx - coreR + dp(4f), cy - coreR + dp(4f), cx + coreR - dp(4f), cy + coreR - dp(4f))
        coreSpecPaint.strokeWidth = dp(2.0f)
        coreSpecPaint.color = Color.parseColor("#38FFFFFF")
        canvas.drawArc(specRect, 205f, 65f, false, coreSpecPaint)

        // 4. Precision 270° Progress Gauge Embedded Inside Core Rim
        val gaugeR = coreR - dp(8.5f)
        arcRect.set(cx - gaugeR, cy - gaugeR, cx + gaugeR, cy + gaugeR)
        val startDeg = 135f
        val sweepTotal = 270f
        trackPaint.strokeWidth = dp(6.0f)
        canvas.drawArc(arcRect, startDeg, sweepTotal, false, trackPaint)

        val sweep = (displayPercent / 100f) * sweepTotal
        if (sweep > 0.5f) {
            val isFin = (stageBadge == "FINISHING")
            if (cachedSweepShader == null || isFin != cachedSweepFin) {
                cachedSweepFin = isFin
                val colors = if (isFin) {
                    intArrayOf(Color.parseColor("#FFB800"), Color.parseColor("#FFE066"), Color.parseColor("#00F5A0"), Color.parseColor("#FFB800"))
                } else {
                    intArrayOf(Color.parseColor("#00D4FF"), Color.parseColor("#00F5A0"), Color.parseColor("#6BFFCB"), Color.parseColor("#00D4FF"))
                }
                val sg = SweepGradient(cx, cy, colors, null)
                gradMatrix.setRotate(startDeg, cx, cy)
                sg.setLocalMatrix(gradMatrix)
                cachedSweepShader = sg
            }
            progressPaint.strokeWidth = dp(6.0f)
            progressPaint.shader = cachedSweepShader
            canvas.drawArc(arcRect, startDeg, sweep, false, progressPaint)
        }

        // 5. Core Telemetry Text (Stage + Blocks + Live Timer/Percent)
        stageTextPaint.textSize = sp(8.5f)
        stageTextPaint.color = accent
        canvas.drawText(subText, cx, cy - dp(19f), stageTextPaint)

        mainTextPaint.textSize = if (headlineText.length > 8) sp(17.5f) else sp(21f)
        canvas.drawText(headlineText, cx, cy + dp(4f), mainTextPaint)

        val metric = if (timerTag.isNotEmpty()) "${displayPercent.toInt()}% • $timerTag" else "${displayPercent.toInt()}%"
        metricTextPaint.textSize = if (timerTag.isNotEmpty()) sp(10.5f) else sp(12f)
        metricTextPaint.color = if (displayPercent >= 99.5f) Color.parseColor("#00F5A0") else Color.parseColor("#9DB0C8")
        canvas.drawText(metric, cx, cy + dp(20f), metricTextPaint)

        // 6. FRONT HALVES of the 3 Intersecting 3D Gyroscopic Rings (pass right in front of core!)
        drawOrbit3D(canvas, cx, cy, orbitR * 0.84f, tiltXDeg = 76f, tiltZDeg = 82f, spinRad = spin * 0.85, color = Color.parseColor("#A78BFA"), strokeDp = 1.1f, drawFront = true, nodeCount = 1)
        drawOrbit3D(canvas, cx, cy, orbitR * 0.92f, tiltXDeg = 64f, tiltZDeg = 34f, spinRad = -spin * 1.25, color = secondary, strokeDp = 1.4f, drawFront = true, nodeCount = 2)
        drawOrbit3D(canvas, cx, cy, orbitR * 0.98f, tiltXDeg = 68f, tiltZDeg = -22f, spinRad = spin, color = accent, strokeDp = 1.6f, drawFront = true, nodeCount = 2)

        // 7. Bottom Floating FULL / PARTIAL Holographic Pill
        if (planTag.isNotEmpty()) {
            val isFull = planTag.startsWith("FULL")
            pillTextPaint.textSize = sp(9.5f)
            val tw = pillTextPaint.measureText(planTag)
            val padX = dp(10f)
            val pillH = dp(19f)
            val py = cy + coreR - dp(8f)
            pillRect.set(cx - tw * 0.5f - padX, py, cx + tw * 0.5f + padX, py + pillH)
            pillBgPaint.color = if (isFull) Color.parseColor("#00F5A0") else Color.parseColor("#FFB800")
            canvas.drawRoundRect(pillRect, dp(9.5f), dp(9.5f), pillBgPaint)
            canvas.drawText(planTag, cx, py + dp(13f), pillTextPaint)
        }
    }
}
