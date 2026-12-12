package com.alpaca.bot

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator

class ShimmerIgnitionButton @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var isLiveRunning: Boolean = false
    private var isWindowVis: Boolean = true
    private var sheenPhase: Float = 0f
    private var anim: ValueAnimator? = null

    private var cachedW: Int = 0
    private var cachedH: Int = 0
    private var cachedMode: Boolean = false

    private val dm = resources.displayMetrics
    private fun dp(v: Float): Float = v * dm.density
    private fun sp(v: Float): Float = v * dm.scaledDensity

    private val faceRect = RectF()
    private val baseRect = RectF()
    private val clipPath = Path()
    private val sheenMatrix = Matrix()

    private val basePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val facePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dm.density * 1.2f
    }
    private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }

    init {
        isClickable = true
        isFocusable = true
    }

    fun setEngineRunning(running: Boolean) {
        if (isLiveRunning != running) {
            isLiveRunning = running
            cachedW = 0
            invalidate()
        }
    }

    private fun syncAnim() {
        if (isWindowVis && visibility == VISIBLE) {
            if (anim?.isRunning == true) return
            anim = ValueAnimator.ofFloat(-0.4f, 1.4f).apply {
                duration = 2800L
                repeatCount = ValueAnimator.INFINITE
                interpolator = LinearInterpolator()
                addUpdateListener {
                    sheenPhase = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        } else {
            anim?.cancel()
            anim = null
        }
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        isWindowVis = (visibility == VISIBLE)
        syncAnim()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        isWindowVis = (windowVisibility == VISIBLE)
        syncAnim()
    }

    override fun onDetachedFromWindow() {
        isWindowVis = false
        anim?.cancel()
        anim = null
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val bevel = dp(3.5f)
        val r = dp(18f)
        baseRect.set(0f, bevel, w, h)
        faceRect.set(0f, 0f, w, h - bevel)

        if (width != cachedW || height != cachedH || isLiveRunning != cachedMode) {
            cachedW = width
            cachedH = height
            cachedMode = isLiveRunning
            if (isLiveRunning) {
                basePaint.color = Color.parseColor("#8F102F")
                facePaint.shader = LinearGradient(
                    0f, 0f, w, h,
                    intArrayOf(Color.parseColor("#FF3366"), Color.parseColor("#D61646")),
                    null, Shader.TileMode.CLAMP
                )
                rimPaint.color = Color.parseColor("#99FF88AA")
            } else {
                basePaint.color = Color.parseColor("#007A59")
                facePaint.shader = LinearGradient(
                    0f, 0f, w, h,
                    intArrayOf(Color.parseColor("#00F5A0"), Color.parseColor("#00C4E8")),
                    null, Shader.TileMode.CLAMP
                )
                rimPaint.color = Color.parseColor("#AAFFFFFF")
            }
            sheenPaint.shader = LinearGradient(
                0f, 0f, w * 0.32f, h * 0.55f,
                intArrayOf(Color.TRANSPARENT, Color.parseColor("#58FFFFFF"), Color.TRANSPARENT),
                floatArrayOf(0f, 0.5f, 1f),
                Shader.TileMode.CLAMP
            )
            clipPath.reset()
            clipPath.addRoundRect(faceRect, r, r, Path.Direction.CW)
        }

        // 1. 3D Extruded Bottom Edge Bevel
        canvas.drawRoundRect(baseRect, r, r, basePaint)
        // 2. Main Glowing Top Face
        canvas.drawRoundRect(faceRect, r, r, facePaint)
        // 3. Sweeping Specular Light Sheen clipped strictly to face
        canvas.save()
        canvas.clipPath(clipPath)
        sheenMatrix.setTranslate(sheenPhase * w, 0f)
        sheenPaint.shader?.setLocalMatrix(sheenMatrix)
        canvas.drawRect(faceRect, sheenPaint)
        canvas.restore()
        // 4. Crisp Rim Highlight
        canvas.drawRoundRect(faceRect, r, r, rimPaint)
        // 5. High-Contrast Label
        labelPaint.textSize = sp(14.5f)
        labelPaint.color = if (isLiveRunning) Color.WHITE else Color.parseColor("#03130E")
        val label = if (isLiveRunning) "■   ABORT ENGINE" else "⚡  ENGAGE ENGINE"
        val ty = faceRect.centerY() - (labelPaint.descent() + labelPaint.ascent()) * 0.5f
        canvas.drawText(label, w * 0.5f, ty, labelPaint)
    }
}
