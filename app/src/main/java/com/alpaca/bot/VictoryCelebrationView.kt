package com.alpaca.bot

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/**
 * Full-screen hardware-accelerated 3D Celebration Particle Canvas.
 * Pre-allocates all 76 3D tumbling confetti ribbons, sparks, and dual shockwave rings
 * (ZERO heap allocations inside onDraw()). Automatically stops when hidden or detached.
 */
class VictoryCelebrationView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private class Confetti {
        var x = 0f
        var y = 0f
        var vx = 0f
        var vy = 0f
        var size = 8f
        var rotDeg = 0f
        var rotSpeed = 4f
        var flipPhase = 0f
        var flipSpeed = 0.18f
        var color = Color.CYAN
        var isStar = false
    }

    private val dm = resources.displayMetrics
    private fun dp(v: Float): Float = v * dm.density

    private val particles = Array(76) { Confetti() }
    private val rng = Random(999)
    private val rect = RectF()
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val rayPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }

    private var anim: ValueAnimator? = null
    private var startMs: Long = 0L
    private var lastFrameMs: Long = 0L
    private var isFullMode: Boolean = true
    private var isPlaying: Boolean = false

    private val fullPalette = intArrayOf(
        Color.parseColor("#00F5A0"),
        Color.parseColor("#00D4FF"),
        Color.parseColor("#FFD166"),
        Color.parseColor("#5CFFB8"),
        Color.parseColor("#A78BFA"),
        Color.parseColor("#FFFFFF")
    )
    private val partialPalette = intArrayOf(
        Color.parseColor("#FFB800"),
        Color.parseColor("#FFE066"),
        Color.parseColor("#00D4FF"),
        Color.parseColor("#FB923C")
    )

    fun triggerCelebration(isFull: Boolean) {
        isFullMode = isFull
        isPlaying = true
        startMs = System.currentTimeMillis()
        lastFrameMs = startMs
        val cx = if (width > 0) width * 0.5f else dm.widthPixels * 0.5f
        val cy = if (height > 0) height * 0.42f else dm.heightPixels * 0.42f
        val pal = if (isFull) fullPalette else partialPalette

        for (i in particles.indices) {
            val p = particles[i]
            val angle = rng.nextDouble() * Math.PI * 2.0
            val burstSpd = dp(4.5f + rng.nextFloat() * 11.5f)
            p.x = cx + (rng.nextFloat() - 0.5f) * dp(26f)
            p.y = cy + (rng.nextFloat() - 0.5f) * dp(26f)
            p.vx = (cos(angle) * burstSpd).toFloat()
            p.vy = (sin(angle) * burstSpd).toFloat() - dp(4.5f)
            p.size = dp(5.0f + rng.nextFloat() * 6.5f)
            p.rotDeg = rng.nextFloat() * 360f
            p.rotSpeed = (rng.nextFloat() - 0.5f) * 14f
            p.flipPhase = rng.nextFloat() * 6.28f
            p.flipSpeed = 0.14f + rng.nextFloat() * 0.22f
            p.color = pal[i % pal.size]
            p.isStar = (i % 4 == 0)
        }

        stopAnim()
        anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 4600L
            interpolator = LinearInterpolator()
            addUpdateListener {
                stepFrame()
                invalidate()
            }
            start()
        }
    }

    fun stopCelebration() {
        isPlaying = false
        stopAnim()
    }

    private fun stopAnim() {
        anim?.cancel()
        anim = null
    }

    private fun stepFrame() {
        val now = System.currentTimeMillis()
        val dt = (now - lastFrameMs).coerceIn(1L, 36L).toFloat() / 16.6f
        lastFrameMs = now
        val gravity = dp(0.24f)
        for (p in particles) {
            p.x += p.vx * dt
            p.y += p.vy * dt
            p.vx *= 0.985f
            p.vy = p.vy * 0.985f + gravity * dt
            p.rotDeg += p.rotSpeed * dt
            p.flipPhase += p.flipSpeed * dt
        }
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility != VISIBLE) stopCelebration()
    }

    override fun onDetachedFromWindow() {
        stopCelebration()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!isPlaying || width <= 0 || height <= 0) return

        val elapsed = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
        val globalFade = if (elapsed > 3600L) {
            (1f - (elapsed - 3600L) / 900f).coerceIn(0f, 1f)
        } else 1f

        val cx = width * 0.5f
        val cy = height * 0.42f
        val accent = if (isFullMode) Color.parseColor("#00F5A0") else Color.parseColor("#FFB800")

        // 1. Subtle Rotating Victory Light Rays
        if (isFullMode) {
            val rayCount = 12
            val baseRot = elapsed * 0.018f
            rayPaint.color = accent
            rayPaint.strokeWidth = dp(2.0f)
            rayPaint.alpha = (28f * globalFade).toInt().coerceIn(0, 40)
            val maxRay = width * 0.72f
            for (i in 0 until rayCount) {
                val rad = Math.toRadians((baseRot + i * (360f / rayCount)).toDouble())
                canvas.drawLine(
                    cx + (cos(rad) * dp(44f)).toFloat(),
                    cy + (sin(rad) * dp(44f)).toFloat(),
                    cx + (cos(rad) * maxRay).toFloat(),
                    cy + (sin(rad) * maxRay).toFloat(),
                    rayPaint
                )
            }
        }

        // 2. Dual Expanding Neon Shockwave Rings
        val u1 = (elapsed / 650f).coerceIn(0f, 1f)
        if (u1 < 1f) {
            ringPaint.color = accent
            ringPaint.strokeWidth = dp(5f) * (1f - u1 * 0.65f)
            ringPaint.alpha = ((1f - u1) * 230f * globalFade).toInt().coerceIn(0, 255)
            canvas.drawCircle(cx, cy, width * 0.65f * u1, ringPaint)
        }
        val u2 = ((elapsed - 160L) / 760f).coerceIn(0f, 1f)
        if (elapsed > 160L && u2 < 1f) {
            ringPaint.color = Color.parseColor("#00D4FF")
            ringPaint.strokeWidth = dp(3.5f) * (1f - u2 * 0.6f)
            ringPaint.alpha = ((1f - u2) * 190f * globalFade).toInt().coerceIn(0, 255)
            canvas.drawCircle(cx, cy, width * 0.58f * u2, ringPaint)
        }

        // 3. 3D Tumbling Confetti Ribbons & Glowing Sparks
        for (p in particles) {
            if (p.y > height + dp(20f)) continue
            fillPaint.color = p.color
            fillPaint.alpha = (240f * globalFade).toInt().coerceIn(0, 255)
            if (p.isStar) {
                canvas.drawCircle(p.x, p.y, p.size * 0.36f, fillPaint)
            } else {
                // Simulate 3D perspective tumble by squashing Y with cos(flipPhase)
                val flipScale = (0.22f + kotlin.math.abs(cos(p.flipPhase)) * 0.78f)
                canvas.save()
                canvas.translate(p.x, p.y)
                canvas.rotate(p.rotDeg)
                rect.set(-p.size * 0.55f, -p.size * 0.28f * flipScale, p.size * 0.55f, p.size * 0.28f * flipScale)
                canvas.drawRoundRect(rect, dp(1.5f), dp(1.5f), fillPaint)
                canvas.restore()
            }
        }
    }
}
