package com.alpaca.bot

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface

/**
 * Pure Light Crystal Crazy Alpaca Tile Renderer (v5.8 — Zero-GC in onDraw).
 *  - Open tiles: pure crisp white porcelain face + bamboo green 3D lip + soft drop shadow.
 *  - Covered tiles: clear cool-grey veiled face so top vs. hidden is obvious in 0.1 seconds.
 *  - Local X-Ray Glass Lid: tapped tile turns frosted translucent glass so you see directly
 *    through it to the tile hiding behind it!
 *  - Nearest Match Badge (★): crisp Ocean Blue highlight on nearest matching same-type tiles.
 */
class BoardTileRenderer(private val density: Float, private val scaledDensity: Float) {

    private fun dp(v: Float): Float = v * density
    private fun sp(v: Float): Float = v * scaledDensity

    private val rectShadow = RectF()
    private val rectSide = RectF()
    private val rectMain = RectF()
    private val rectGloss = RectF()
    private val rectAux = RectF()
    private val rectMiniPill = RectF()
    private val vectorPath = Path()

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val glyphPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val badgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }

    companion object {
        val TYPE_NAMES = arrayOf(
            "Unknown", "Diamond", "Cotton", "Milk", "Gloves", "Corn", "Cheese", "Leaf",
            "Socks", "Carrot", "Peas", "Yarn", "Cap", "Fork", "Cake", "Meat", "Barbeque"
        )

        val TYPE_GLYPHS = arrayOf(
            "?", "", "", "🥛", "🧤", "🌽", "🧀", "",
            "🧦", "🥕", "", "🧶", "🧢", "🍴", "🍰", "🥩", "🍢"
        )

        val TYPE_EMOJIS_TEXT = arrayOf(
            "❓", "💎", "☁️", "🥛", "🧤", "🌽", "🧀", "🍃",
            "🧦", "🥕", "🫛", "🧶", "🧢", "🍴", "🍰", "🥩", "🍢"
        )

        val ACCENT_RIMS = intArrayOf(
            Color.parseColor("#64748B"),
            Color.parseColor("#0284C7"),
            Color.parseColor("#94A3B8"),
            Color.parseColor("#0EA5E9"),
            Color.parseColor("#EC4899"),
            Color.parseColor("#CA8A04"),
            Color.parseColor("#D97706"),
            Color.parseColor("#16A34A"),
            Color.parseColor("#E11D48"),
            Color.parseColor("#EA580C"),
            Color.parseColor("#16A34A"),
            Color.parseColor("#DB2777"),
            Color.parseColor("#2563EB"),
            Color.parseColor("#64748B"),
            Color.parseColor("#EC4899"),
            Color.parseColor("#DC2626"),
            Color.parseColor("#EA580C")
        )

        fun typeSlot(t: Int): Int = if (t in 1..16) t else (1 + ((t - 1).coerceAtLeast(0) % 16))
        fun typeName(t: Int): String = TYPE_NAMES[typeSlot(t)]
        fun typeEmojiLabel(t: Int): String = "${TYPE_EMOJIS_TEXT[typeSlot(t)]} ${TYPE_NAMES[typeSlot(t)]}"
        fun accentRim(t: Int): Int = ACCENT_RIMS[typeSlot(t)]
    }

    fun drawSymbol(canvas: Canvas, tSlot: Int, cx: Float, cy: Float, sizePx: Float, alpha: Int) {
        when (tSlot) {
            1 -> {
                val w = sizePx * 0.33f
                val h = sizePx * 0.30f
                vectorPath.reset()
                vectorPath.moveTo(cx - w * 0.62f, cy - h * 0.85f)
                vectorPath.lineTo(cx + w * 0.62f, cy - h * 0.85f)
                vectorPath.lineTo(cx + w, cy - h * 0.15f)
                vectorPath.lineTo(cx, cy + h * 0.95f)
                vectorPath.lineTo(cx - w, cy - h * 0.15f)
                vectorPath.close()
                fillPaint.color = Color.parseColor("#38BDF8")
                fillPaint.alpha = alpha
                canvas.drawPath(vectorPath, fillPaint)
                vectorPath.reset()
                vectorPath.moveTo(cx - w * 0.55f, cy - h * 0.80f)
                vectorPath.lineTo(cx + w * 0.55f, cy - h * 0.80f)
                vectorPath.lineTo(cx + w * 0.32f, cy - h * 0.15f)
                vectorPath.lineTo(cx - w * 0.32f, cy - h * 0.15f)
                vectorPath.close()
                fillPaint.color = Color.parseColor("#BAE6FD")
                fillPaint.alpha = alpha
                canvas.drawPath(vectorPath, fillPaint)
                strokePaint.color = Color.parseColor("#E0F2FE")
                strokePaint.alpha = alpha
                strokePaint.strokeWidth = dp(0.95f)
                canvas.drawLine(cx - w, cy - h * 0.15f, cx + w, cy - h * 0.15f, strokePaint)
                canvas.drawLine(cx - w * 0.32f, cy - h * 0.15f, cx, cy + h * 0.95f, strokePaint)
                canvas.drawLine(cx + w * 0.32f, cy - h * 0.15f, cx, cy + h * 0.95f, strokePaint)
                return
            }
            2 -> {
                val r = sizePx * 0.145f
                vectorPath.reset()
                vectorPath.moveTo(cx - r * 1.4f, cy + r * 0.95f)
                vectorPath.quadTo(cx, cy + r * 0.55f, cx + r * 1.4f, cy + r * 0.95f)
                vectorPath.lineTo(cx, cy + r * 1.65f)
                vectorPath.close()
                fillPaint.color = Color.parseColor("#16A34A")
                fillPaint.alpha = alpha
                canvas.drawPath(vectorPath, fillPaint)
                fillPaint.color = Color.parseColor("#CBD5E1")
                fillPaint.alpha = alpha
                canvas.drawCircle(cx, cy + r * 0.2f, r * 1.38f, fillPaint)
                fillPaint.color = Color.WHITE
                fillPaint.alpha = alpha
                canvas.drawCircle(cx - r * 0.85f, cy + r * 0.12f, r * 0.95f, fillPaint)
                canvas.drawCircle(cx + r * 0.85f, cy + r * 0.12f, r * 0.95f, fillPaint)
                canvas.drawCircle(cx - r * 0.42f, cy - r * 0.62f, r * 0.95f, fillPaint)
                canvas.drawCircle(cx + r * 0.42f, cy - r * 0.62f, r * 0.95f, fillPaint)
                canvas.drawCircle(cx, cy - r * 0.15f, r * 0.98f, fillPaint)
                strokePaint.color = Color.parseColor("#64748B")
                strokePaint.alpha = (alpha * 0.78f).toInt()
                strokePaint.strokeWidth = dp(0.85f)
                canvas.drawCircle(cx - r * 0.85f, cy + r * 0.12f, r * 0.95f, strokePaint)
                canvas.drawCircle(cx + r * 0.85f, cy + r * 0.12f, r * 0.95f, strokePaint)
                return
            }
            7 -> {
                val s = sizePx * 0.34f
                vectorPath.reset()
                vectorPath.moveTo(cx - s * 0.72f, cy + s * 0.78f)
                vectorPath.quadTo(cx - s * 0.92f, cy - s * 0.48f, cx + s * 0.75f, cy - s * 0.82f)
                vectorPath.quadTo(cx + s * 0.85f, cy + s * 0.55f, cx - s * 0.72f, cy + s * 0.78f)
                fillPaint.color = Color.parseColor("#22C55E")
                fillPaint.alpha = alpha
                canvas.drawPath(vectorPath, fillPaint)
                strokePaint.color = Color.parseColor("#14532D")
                strokePaint.alpha = alpha
                strokePaint.strokeWidth = dp(1.1f)
                canvas.drawPath(vectorPath, strokePaint)
                strokePaint.color = Color.parseColor("#DCFCE7")
                strokePaint.strokeWidth = dp(1.25f)
                canvas.drawLine(cx - s * 0.85f, cy + s * 0.88f, cx + s * 0.55f, cy - s * 0.60f, strokePaint)
                canvas.drawLine(cx - s * 0.10f, cy + s * 0.10f, cx - s * 0.35f, cy - s * 0.32f, strokePaint)
                canvas.drawLine(cx + s * 0.08f, cy - s * 0.08f, cx + s * 0.42f, cy + s * 0.14f, strokePaint)
                return
            }
            10 -> {
                val rx = sizePx * 0.34f
                val ry = sizePx * 0.19f
                canvas.save()
                canvas.translate(cx, cy)
                canvas.rotate(-28f)
                rectAux.set(-rx, -ry, rx, ry)
                fillPaint.color = Color.parseColor("#16A34A")
                fillPaint.alpha = alpha
                canvas.drawRoundRect(rectAux, ry, ry, fillPaint)
                strokePaint.color = Color.parseColor("#14532D")
                strokePaint.alpha = alpha
                strokePaint.strokeWidth = dp(0.95f)
                canvas.drawRoundRect(rectAux, ry, ry, strokePaint)
                val peaR = ry * 0.58f
                fillPaint.color = Color.parseColor("#86EFAC")
                fillPaint.alpha = alpha
                canvas.drawCircle(-rx * 0.50f, 0f, peaR, fillPaint)
                canvas.drawCircle(0f, 0f, peaR, fillPaint)
                canvas.drawCircle(rx * 0.50f, 0f, peaR, fillPaint)
                canvas.restore()
                return
            }
        }
        glyphPaint.textSize = (sizePx * 0.54f).coerceIn(sp(9.0f), sp(25f))
        glyphPaint.alpha = alpha
        val ty = cy - (glyphPaint.descent() + glyphPaint.ascent()) * 0.48f
        canvas.drawText(TYPE_GLYPHS[tSlot], cx, ty, glyphPaint)
    }

    fun drawTileCard(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        halfW: Float,
        halfH: Float,
        tSlot: Int,
        uncovered: Boolean,
        classicIvory: Boolean,
        xRayOn: Boolean,
        drawShadow: Boolean,
        isInspected: Boolean,
        stackDepth: Int,          // -1=Blocking on top, 0=none, 1=1st under, 2=2nd under, 3=3rd under
        isTypeSpotlight: Boolean,
        dimBySpotlight: Boolean,
        depthWall: Float,
        corner: Float,
        showIdBadge: Boolean,
        pulseFrac: Float,
        unlockGlowFrac: Float = 0f,
        stackCountPip: Int = 1,
        ownerPill: String = "",
        isNearestMatch: Boolean = false,
        isXRayGlassLid: Boolean = false
    ) {
        val isDiamond = (tSlot == 1)
        val isHighlighted = isInspected || stackDepth != 0 || isTypeSpotlight || isNearestMatch || unlockGlowFrac > 0.05f

        val lipH = depthWall.coerceIn(dp(1.6f), halfH * 0.24f)
        val faceTop = cy - halfH
        val faceBot = cy + halfH - lipH
        val faceCenterY = (faceTop + faceBot) * 0.5f
        val faceH = (faceBot - faceTop).coerceAtLeast(dp(6f))

        // SPECIAL LOCAL X-RAY GLASS LID MODE:
        // When user taps a tile that has another tile hiding right behind it, this tile renders
        // as crisp translucent glass lifted slightly so you literally SEE THROUGH IT!
        if (isXRayGlassLid) {
            rectMain.set(cx - halfW, faceTop, cx + halfW, faceBot)
            fillPaint.color = Color.parseColor("#8CFFFFFF")
            canvas.drawRoundRect(rectMain, corner, corner, fillPaint)
            strokePaint.color = Color.parseColor("#059669")
            strokePaint.strokeWidth = dp(2.3f + pulseFrac * 0.7f)
            strokePaint.alpha = 255
            canvas.drawRoundRect(rectMain, corner, corner, strokePaint)
            drawSymbol(canvas, tSlot, cx, faceCenterY, faceH * 0.92f, 150)

            val bw = dp(24f); val bh = dp(10.5f)
            rectMiniPill.set(cx + halfW - bw - dp(1f), faceTop + dp(1f), cx + halfW - dp(1f), faceTop + dp(1f) + bh)
            fillPaint.color = Color.parseColor("#059669")
            fillPaint.alpha = 248
            canvas.drawRoundRect(rectMiniPill, dp(3.5f), dp(3.5f), fillPaint)
            badgePaint.textSize = sp(6.4f)
            badgePaint.color = Color.WHITE
            canvas.drawText("PEEK", rectMiniPill.centerX(), rectMiniPill.bottom - dp(2.0f), badgePaint)
            return
        }

        // 1. Soft Realistic Light-Mode Contact Shadow (makes top tiles float cleanly above buried ones!)
        if (drawShadow && !dimBySpotlight) {
            rectShadow.set(
                cx - halfW + dp(0.6f),
                faceTop + dp(1.4f),
                cx + halfW + dp(1.5f),
                cy + halfH + dp(1.8f)
            )
            fillPaint.color = if (uncovered || isHighlighted) Color.parseColor("#320F172A") else Color.parseColor("#180F172A")
            canvas.drawRoundRect(rectShadow, corner, corner, fillPaint)
        }

        // 2. Crisp 3D Bottom Lip (Bamboo Emerald or Sapphire Diamond)
        rectSide.set(cx - halfW, faceTop + lipH, cx + halfW, cy + halfH)
        fillPaint.color = when {
            isDiamond -> Color.parseColor("#0369A1")
            uncovered || isHighlighted -> Color.parseColor("#2F8F5B")
            else -> Color.parseColor("#94A3B8")
        }
        fillPaint.alpha = when {
            isHighlighted -> 255
            dimBySpotlight -> 60
            uncovered -> 255
            xRayOn -> 170
            else -> 235
        }
        canvas.drawRoundRect(rectSide, corner, corner, fillPaint)

        if (!dimBySpotlight) {
            strokePaint.color = when {
                isDiamond -> Color.parseColor("#075985")
                uncovered || isHighlighted -> Color.parseColor("#1F6B41")
                else -> Color.parseColor("#64748B")
            }
            strokePaint.alpha = fillPaint.alpha
            strokePaint.strokeWidth = dp(0.75f)
            canvas.drawRoundRect(rectSide, corner, corner, strokePaint)
        }

        // 3. Main Card Face (Pure Crisp White when open; Clear Cool-Grey when covered!)
        rectMain.set(cx - halfW, faceTop, cx + halfW, faceBot)
        fillPaint.color = when {
            isDiamond && (uncovered || isHighlighted || xRayOn) -> Color.parseColor("#0C4A6E")
            isDiamond -> Color.parseColor("#475569")
            uncovered || isHighlighted -> Color.parseColor("#FFFFFF")
            xRayOn -> Color.parseColor("#F1F5F9")
            else -> Color.parseColor("#D6DEE8")
        }
        fillPaint.alpha = when {
            isHighlighted -> 255
            dimBySpotlight -> 72
            uncovered -> 255
            xRayOn -> 205
            else -> 248
        }
        canvas.drawRoundRect(rectMain, corner, corner, fillPaint)

        // 3b. Subtle Porcelain Top Highlight on Open Tiles
        if (uncovered && !dimBySpotlight && faceH >= dp(14f)) {
            rectGloss.set(cx - halfW + dp(1.6f), faceTop + dp(1.0f), cx + halfW - dp(1.6f), faceTop + faceH * 0.36f)
            fillPaint.color = if (isDiamond) Color.parseColor("#2EBAE6FD") else Color.parseColor("#66FFFFFF")
            canvas.drawRoundRect(rectGloss, corner * 0.7f, corner * 0.7f, fillPaint)
        }

        // 4. High-Contrast Border (Emerald=Selected, Red=Blocking, Blue=Nearest Match, Cyan/Amber=Hidden Underneath)
        strokePaint.strokeWidth = when {
            isInspected -> dp(2.4f + pulseFrac * 0.8f)
            isNearestMatch -> dp(2.2f + pulseFrac * 0.6f)
            unlockGlowFrac > 0.05f -> dp(2.2f)
            isTypeSpotlight -> dp(2.1f)
            stackDepth != 0 -> dp(2.0f + pulseFrac * 0.4f)
            isDiamond -> dp(1.25f)
            else -> dp(1.0f)
        }
        strokePaint.color = when {
            isInspected -> Color.parseColor("#059669")
            isNearestMatch -> Color.parseColor("#0284C7")
            unlockGlowFrac > 0.05f -> Color.parseColor("#10B981")
            isTypeSpotlight -> if (uncovered) Color.parseColor("#059669") else Color.parseColor("#D97706")
            stackDepth == -1 -> Color.parseColor("#E11D48")
            stackDepth == 1 -> Color.parseColor("#0284C7")
            stackDepth == 2 -> Color.parseColor("#D97706")
            stackDepth == 3 -> Color.parseColor("#7C3AED")
            isDiamond -> Color.parseColor("#38BDF8")
            uncovered -> Color.parseColor("#67C590")
            else -> Color.parseColor("#94A3B8")
        }
        strokePaint.alpha = when {
            unlockGlowFrac > 0.05f -> (135 + (unlockGlowFrac * 120f).toInt()).coerceIn(135, 255)
            isHighlighted -> 255
            dimBySpotlight -> 55
            uncovered -> 250
            xRayOn -> 180
            else -> 175
        }
        canvas.drawRoundRect(rectMain, corner, corner, strokePaint)

        // 5. Large Crisp Centered Icon
        val gAlpha = when {
            isHighlighted -> 255
            dimBySpotlight -> 58
            uncovered -> 255
            xRayOn -> 215
            else -> 115
        }
        drawSymbol(canvas, tSlot, cx, faceCenterY, faceH, gAlpha)

        // 6. Unlock Pop Halo Flash
        if (unlockGlowFrac > 0.05f) {
            fillPaint.color = Color.parseColor("#10B981")
            fillPaint.alpha = (unlockGlowFrac * 54f).toInt().coerceIn(0, 64)
            canvas.drawRoundRect(rectMain, corner, corner, fillPaint)
        }

        // 7. Ultra-Clean Layman Badges
        if (ownerPill.isNotEmpty()) {
            val pillCol = when (ownerPill) {
                "S1" -> Color.parseColor("#0284C7")
                "S2" -> Color.parseColor("#7C3AED")
                else -> Color.parseColor("#059669")
            }
            val bw = dp(18f); val bh = dp(9.5f)
            rectMiniPill.set(cx + halfW - bw - dp(1f), faceTop + dp(1f), cx + halfW - dp(1f), faceTop + dp(1f) + bh)
            fillPaint.color = pillCol; fillPaint.alpha = 248
            canvas.drawRoundRect(rectMiniPill, dp(3f), dp(3f), fillPaint)
            badgePaint.textSize = sp(6.4f); badgePaint.color = Color.WHITE
            canvas.drawText(ownerPill, rectMiniPill.centerX(), rectMiniPill.bottom - dp(1.8f), badgePaint)
        } else if (isInspected && halfW >= dp(8f)) {
            val bw = dp(20f); val bh = dp(10.2f)
            rectMiniPill.set(cx + halfW - bw - dp(1f), faceTop + dp(1f), cx + halfW - dp(1f), faceTop + dp(1f) + bh)
            fillPaint.color = Color.parseColor("#059669"); fillPaint.alpha = 250
            canvas.drawRoundRect(rectMiniPill, dp(3.2f), dp(3.2f), fillPaint)
            badgePaint.textSize = sp(6.4f); badgePaint.color = Color.WHITE
            canvas.drawText("YOU", rectMiniPill.centerX(), rectMiniPill.bottom - dp(2.0f), badgePaint)
        } else if (isNearestMatch && halfW >= dp(8f)) {
            val bw = dp(15f); val bh = dp(10.5f)
            rectMiniPill.set(cx + halfW - bw - dp(1f), faceTop + dp(1f), cx + halfW - dp(1f), faceTop + dp(1f) + bh)
            fillPaint.color = Color.parseColor("#0284C7"); fillPaint.alpha = 250
            canvas.drawRoundRect(rectMiniPill, dp(3.2f), dp(3.2f), fillPaint)
            badgePaint.textSize = sp(7.0f); badgePaint.color = Color.WHITE
            canvas.drawText("★", rectMiniPill.centerX(), rectMiniPill.bottom - dp(2.0f), badgePaint)
        } else if (stackDepth != 0 && halfW >= dp(8f)) {
            val (tagStr, tagCol) = when (stackDepth) {
                -1 -> "TOP" to Color.parseColor("#E11D48")
                1 -> "1st" to Color.parseColor("#0284C7")
                2 -> "2nd" to Color.parseColor("#D97706")
                else -> "3rd" to Color.parseColor("#7C3AED")
            }
            val bw = dp(17.5f); val bh = dp(10.2f)
            rectMiniPill.set(cx + halfW - bw - dp(1f), faceTop + dp(1f), cx + halfW - dp(1f), faceTop + dp(1f) + bh)
            fillPaint.color = tagCol; fillPaint.alpha = 250
            canvas.drawRoundRect(rectMiniPill, dp(3.2f), dp(3.2f), fillPaint)
            badgePaint.textSize = sp(6.6f); badgePaint.color = Color.WHITE
            canvas.drawText(tagStr, rectMiniPill.centerX(), rectMiniPill.bottom - dp(2.0f), badgePaint)
        } else if (isTypeSpotlight && halfW >= dp(8f)) {
            val bw = dp(14f); val bh = dp(10.2f)
            rectMiniPill.set(cx + halfW - bw - dp(1f), faceTop + dp(1f), cx + halfW - dp(1f), faceTop + dp(1f) + bh)
            fillPaint.color = if (uncovered) Color.parseColor("#059669") else Color.parseColor("#D97706")
            fillPaint.alpha = 250
            canvas.drawRoundRect(rectMiniPill, dp(3f), dp(3f), fillPaint)
            badgePaint.textSize = sp(6.8f); badgePaint.color = Color.WHITE
            canvas.drawText(if (uncovered) "✓" else "🔒", rectMiniPill.centerX(), rectMiniPill.bottom - dp(1.8f), badgePaint)
        } else if (!dimBySpotlight) {
            if (showIdBadge && uncovered && halfW >= dp(12f)) {
                badgePaint.textSize = sp(6.3f)
                badgePaint.color = if (isDiamond) Color.parseColor("#BAE6FD") else Color.parseColor("#64748B")
                canvas.drawText("$tSlot", cx - halfW + dp(5.0f), faceTop + dp(7.6f), badgePaint)
            }
            if (uncovered && stackCountPip > 1 && halfW >= dp(12f)) {
                val txt = "×$stackCountPip"
                val pw = dp(15f); val ph = dp(9.2f)
                rectMiniPill.set(cx + halfW - pw - dp(1.1f), faceBot - ph - dp(1.1f), cx + halfW - dp(1.1f), faceBot - dp(1.1f))
                fillPaint.color = if (stackCountPip >= 5) Color.parseColor("#FEF3C7") else Color.parseColor("#E0F2FE")
                canvas.drawRoundRect(rectMiniPill, dp(3f), dp(3f), fillPaint)
                badgePaint.textSize = sp(6.2f)
                badgePaint.color = if (stackCountPip >= 5) Color.parseColor("#B45309") else Color.parseColor("#0369A1")
                canvas.drawText(txt, rectMiniPill.centerX(), rectMiniPill.bottom - dp(1.6f), badgePaint)
            }
        }
    }
}
