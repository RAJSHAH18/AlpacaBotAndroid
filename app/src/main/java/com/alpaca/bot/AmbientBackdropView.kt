package com.alpaca.bot

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View

/**
 * Clean Minimal Light-Mode Soft Wash Backdrop (Zero background CPU/battery drain!).
 * Paints a calm white-alabaster surface with gentle pastel mint/sky ambient glow.
 */
class AmbientBackdropView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var primaryTint: Int = Color.parseColor("#1410B981")
    private var secondaryTint: Int = Color.parseColor("#120EA5E9")
    private var cachedW: Float = 0f
    private var cachedP: Int = 0
    private var cachedS: Int = 0

    private val wash1 = Paint(Paint.ANTI_ALIAS_FLAG)
    private val wash2 = Paint(Paint.ANTI_ALIAS_FLAG)

    fun setThemeMood(stageBadge: String, planStatus: String, isRunning: Boolean) {
        val (p, s) = when {
            stageBadge == "COMPLETE" && planStatus != "PARTIAL" ->
                Color.parseColor("#1A10B981") to Color.parseColor("#140EA5E9")
            stageBadge == "FINISHING" || planStatus == "PARTIAL" ->
                Color.parseColor("#1AF59E0B") to Color.parseColor("#12FB923C")
            stageBadge == "STAGE 1" || stageBadge == "STAGE 2" || isRunning ->
                Color.parseColor("#160EA5E9") to Color.parseColor("#1410B981")
            else ->
                Color.parseColor("#1410B981") to Color.parseColor("#120EA5E9")
        }
        if (p != primaryTint || s != secondaryTint) {
            primaryTint = p
            secondaryTint = s
            cachedP = 0
            cachedS = 0
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val r = w * 0.72f
        if (w != cachedW || primaryTint != cachedP || secondaryTint != cachedS) {
            cachedW = w
            cachedP = primaryTint
            cachedS = secondaryTint
            wash1.shader = RadialGradient(
                w * 0.86f, h * 0.08f, r.coerceAtLeast(1f),
                intArrayOf(primaryTint, Color.TRANSPARENT),
                floatArrayOf(0f, 1f), Shader.TileMode.CLAMP
            )
            wash2.shader = RadialGradient(
                w * 0.12f, h * 0.85f, r.coerceAtLeast(1f),
                intArrayOf(secondaryTint, Color.TRANSPARENT),
                floatArrayOf(0f, 1f), Shader.TileMode.CLAMP
            )
        }
        canvas.drawRect(0f, 0f, w, h, wash1)
        canvas.drawRect(0f, 0f, w, h, wash2)
    }
}
