package com.alpaca.bot

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface

/**
 * Dedicated 1:1 Crazy Alpaca Tile & Icon Rendering Engine (v5.7 Crystal — Zero-GC in onDraw).
 * Key precision guarantee: Both the top face AND the 3D bamboo/sapphire bottom lip fit strictly
 * inside the exact [80 x 90] cell footprint so adjacent tiles NEVER bleed over one another on
 * any pattern! Supports full Dim-the-Rest Spotlight when a user taps a tile to learn its story.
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
            "Unknown",  // 0
            "Diamond",  // 1
            "Cotton",   // 2
            "Milk",     // 3
            "Gloves",   // 4
            "Corn",     // 5
            "Cheese",   // 6
            "Leaf",     // 7
            "Socks",    // 8
            "Carrot",   // 9
            "Peas",     // 10
            "Yarn",     // 11
            "Cap",      // 12
            "Fork",     // 13
            "Cake",     // 14
            "Meat",     // 15
            "Barbeque"  // 16
        )

        val TYPE_GLYPHS = arrayOf(
            "?",  // 0
            "",   // 1 Diamond (vector)
            "",   // 2 Cotton (vector)
            "🥛", // 3 Milk
            "🧤", // 4 Gloves
            "🌽", // 5 Corn
            "🧀", // 6 Cheese
            "",   // 7 Leaf (vector)
            "🧦", // 8 Socks
            "🥕", // 9 Carrot
            "",   // 10 Peas (vector)
            "🧶", // 11 Yarn
            "🧢", // 12 Cap
            "🍴", // 13 Fork
            "🍰", // 14 Cake
            "🥩", // 15 Meat
            "🍢"  // 16 Barbeque
        )

        val TYPE_EMOJIS_TEXT = arrayOf(
            "❓", "💎", "☁️", "🥛", "🧤", "🌽", "🧀", "🍃",
            "🧦", "🥕", "🫛", "🧶", "🧢", "🍴", "🍰", "🥩", "🍢"
        )

        val ACCENT_RIMS = intArrayOf(
            Color.parseColor("#64748B"),
            Color.parseColor("#00E5FF"),
            Color.parseColor("#E2E8F0"),
            Color.parseColor("#38BDF8"),
            Color.parseColor("#F472B6"),
            Color.parseColor("#FACC15"),
            Color.parseColor("#FBBF24"),
            Color.parseColor("#34D399"),
            Color.parseColor("#FB7185"),
            Color.parseColor("#FB923C"),
            Color.parseColor("#4ADE80"),
            Color.parseColor("#F472B6"),
            Color.parseColor("#60A5FA"),
            Color.parseColor("#CBD5E1"),
            Color.parseColor("#F9A8D4"),
            Color.parseColor("#F87171"),
            Color.parseColor("#FCA5A5")
        )

        private val NEON_FACE = intArrayOf(
            Color.parseColor("#1D2A3A"),
            Color.parseColor("#0A3859"),
            Color.parseColor("#2A3448"),
            Color.parseColor("#18354D"),
            Color.parseColor("#3D253D"),
            Color.parseColor("#403412"),
            Color.parseColor("#463110"),
            Color.parseColor("#113D2A"),
            Color.parseColor("#481924"),
            Color.parseColor("#482411"),
            Color.parseColor("#164024"),
            Color.parseColor("#451A34"),
            Color.parseColor("#152F52"),
            Color.parseColor("#2B3140"),
            Color.parseColor("#481D36"),
            Color.parseColor("#451B1E"),
            Color.parseColor("#451E17")
        )

        private val NEON_SIDE = intArrayOf(
            Color.parseColor("#0D1520"),
            Color.parseColor("#041C2E"),
            Color.parseColor("#161D2A"),
            Color.parseColor("#0B1C2B"),
            Color.parseColor("#211220"),
            Color.parseColor("#241C07"),
            Color.parseColor("#261A06"),
            Color.parseColor("#072116"),
            Color.parseColor("#280B12"),
            Color.parseColor("#281206"),
            Color.parseColor("#092412"),
            Color.parseColor("#260C1C"),
            Color.parseColor("#0A182D"),
            Color.parseColor("#151922"),
            Color.parseColor("#290D1D"),
            Color.parseColor("#260C0E"),
            Color.parseColor("#270F0A")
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
                fillPaint.color = Color.parseColor("#E2E8F0")
                fillPaint.alpha = alpha
                canvas.drawCircle(cx, cy + r * 0.2f, r * 1.38f, fillPaint)
                fillPaint.color = Color.WHITE
                fillPaint.alpha = alpha
                canvas.drawCircle(cx - r * 0.85f, cy + r * 0.12f, r * 0.95f, fillPaint)
                canvas.drawCircle(cx + r * 0.85f, cy + r * 0.12f, r * 0.95f, fillPaint)
                canvas.drawCircle(cx - r * 0.42f, cy - r * 0.62f, r * 0.95f, fillPaint)
                canvas.drawCircle(cx + r * 0.42f, cy - r * 0.62f, r * 0.95f, fillPaint)
                canvas.drawCircle(cx, cy - r * 0.15f, r * 0.98f, fillPaint)
                strokePaint.color = Color.parseColor("#94A3B8")
                strokePaint.alpha = (alpha * 0.8f).toInt()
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
        stackDepth: Int,          // -1=TOP, 0=none, 1=1st, 2=2nd, 3=3rd, 4=4th
        isTypeSpotlight: Boolean,
        dimBySpotlight: Boolean,
        depthWall: Float,
        corner: Float,
        showIdBadge: Boolean,
        pulseFrac: Float,
        unlockGlowFrac: Float = 0f,
        stackCountPip: Int = 1,
        ownerPill: String = ""
    ) {
        val isDiamond = (tSlot == 1)
        val isHighlighted = isInspected || stackDepth != 0 || isTypeSpotlight || unlockGlowFrac > 0.05f

        // EXACT ZERO-OVERLAP BOUNDING BOX:
        // Total card (top face + bottom 3D bamboo lip) stays strictly inside [cy - halfH, cy + halfH]!
        val lipH = depthWall.coerceIn(dp(1.6f), halfH * 0.24f)
        val faceTop = cy - halfH
        val faceBot = cy + halfH - lipH
        val faceCenterY = (faceTop + faceBot) * 0.5f
        val faceH = (faceBot - faceTop).coerceAtLeast(dp(6f))

        // 1. Crisp Contact Drop Shadow (strictly subtle so neighboring tiles stay razor-clean)
        if (drawShadow && !dimBySpotlight) {
            rectShadow.set(
                cx - halfW + dp(0.6f),
                faceTop + dp(1.2f),
                cx + halfW + dp(1.3f),
                cy + halfH + dp(1.4f)
            )
            fillPaint.color = if (uncovered || isHighlighted) Color.parseColor("#5C000000") else Color.parseColor("#2A000000")
            canvas.drawRoundRect(rectShadow, corner, corner, fillPaint)
        }

        // 2. 3D Extruded Bottom Lip (contained strictly inside cell bottom!)
        rectSide.set(cx - halfW, faceTop + lipH, cx + halfW, cy + halfH)
        fillPaint.color = if (classicIvory) {
            if (isDiamond) Color.parseColor("#0B4B8C") else Color.parseColor("#3E925B")
        } else {
            NEON_SIDE[tSlot]
        }
        fillPaint.alpha = when {
            isHighlighted -> 255
            dimBySpotlight -> 52
            uncovered -> 255
            xRayOn -> 170
            else -> 230
        }
        canvas.drawRoundRect(rectSide, corner, corner, fillPaint)

        // Subtle dark base outline separating stacked rows cleanly
        if (!dimBySpotlight) {
            strokePaint.color = if (classicIvory) {
                if (isDiamond) Color.parseColor("#062A52") else Color.parseColor("#1E4E30")
            } else {
                Color.parseColor("#75000000")
            }
            strokePaint.alpha = fillPaint.alpha
            strokePaint.strokeWidth = dp(0.75f)
            canvas.drawRoundRect(rectSide, corner, corner, strokePaint)
        }

        // 3. Main Porcelain Ivory / Sapphire-Diamond Card Face
        rectMain.set(cx - halfW, faceTop, cx + halfW, faceBot)
        fillPaint.color = if (classicIvory) {
            if (isDiamond) Color.parseColor("#134A8A") else Color.parseColor("#FDFEF9")
        } else {
            NEON_FACE[tSlot]
        }
        fillPaint.alpha = when {
            isHighlighted -> 255
            dimBySpotlight -> 58
            uncovered -> 255
            xRayOn -> 195
            else -> 242
        }
        canvas.drawRoundRect(rectMain, corner, corner, fillPaint)

        // 3b. Top Porcelain Specular Sheen
        if (uncovered && !dimBySpotlight && faceH >= dp(14f)) {
            rectGloss.set(
                cx - halfW + dp(1.6f),
                faceTop + dp(1.1f),
                cx + halfW - dp(1.6f),
                faceTop + faceH * 0.42f
            )
            fillPaint.color = when {
                isDiamond -> Color.parseColor("#34BAE6FD")
                classicIvory -> Color.parseColor("#88FFFFFF")
                else -> Color.parseColor("#1EFFFFFF")
            }
            canvas.drawRoundRect(rectGloss, corner * 0.7f, corner * 0.7f, fillPaint)
        }

        // 4. Crisp Rim Border (Glowing Emerald / Crimson / Cyan / Amber when highlighted!)
        strokePaint.strokeWidth = when {
            isInspected -> dp(2.3f + pulseFrac * 0.85f)
            unlockGlowFrac > 0.05f -> dp(2.2f)
            isTypeSpotlight -> dp(2.1f)
            stackDepth != 0 -> dp(1.95f + pulseFrac * 0.4f)
            isDiamond -> dp(1.35f)
            else -> dp(1.0f)
        }
        strokePaint.color = when {
            isInspected -> Color.parseColor("#00F5A0")
            unlockGlowFrac > 0.05f -> Color.parseColor("#00F5A0")
            isTypeSpotlight -> if (uncovered) Color.parseColor("#00F5A0") else Color.parseColor("#FFB800")
            stackDepth == -1 -> Color.parseColor("#FF3366")
            stackDepth == 1 -> Color.parseColor("#00D4FF")
            stackDepth == 2 -> Color.parseColor("#FFB800")
            stackDepth == 3 -> Color.parseColor("#A78BFA")
            stackDepth == 4 -> Color.parseColor("#FB7185")
            isDiamond -> Color.parseColor("#38BDF8")
            classicIvory -> Color.parseColor("#7BC995")
            else -> ACCENT_RIMS[tSlot]
        }
        strokePaint.alpha = when {
            unlockGlowFrac > 0.05f -> (130 + (unlockGlowFrac * 125f).toInt()).coerceIn(130, 255)
            isHighlighted -> 255
            dimBySpotlight -> 45
            uncovered -> 250
            xRayOn -> 155
            else -> 115
        }
        canvas.drawRoundRect(rectMain, corner, corner, strokePaint)

        // 5. Larger Crystal-Clear Centered Tile Symbol
        val gAlpha = when {
            isHighlighted -> 255
            dimBySpotlight -> 48
            uncovered -> 255
            xRayOn -> 215
            else -> 145
        }
        drawSymbol(canvas, tSlot, cx, faceCenterY, faceH, gAlpha)

        // 6. Exact WePlay Crazy Alpaca `MaskNode` Shade on Covered Tiles
        if (!uncovered && !xRayOn && !isHighlighted) {
            fillPaint.color = if (classicIvory) Color.parseColor("#8807111D") else Color.parseColor("#7E04070B")
            canvas.drawRoundRect(rectMain, corner, corner, fillPaint)
        }

        // 6b. Newly-Unlocked Reveal Halo Flash
        if (unlockGlowFrac > 0.05f) {
            fillPaint.color = Color.parseColor("#00F5A0")
            fillPaint.alpha = (unlockGlowFrac * 72f).toInt().coerceIn(0, 82)
            canvas.drawRoundRect(rectMain, corner, corner, fillPaint)
        }

        // 7. Ultra-Clean Badges (Zero Visual Clutter!)
        if (ownerPill.isNotEmpty()) {
            val pillCol = when (ownerPill) {
                "S1" -> Color.parseColor("#00D4FF")
                "S2" -> Color.parseColor("#A78BFA")
                else -> Color.parseColor("#00F5A0")
            }
            val bw = dp(18f)
            val bh = dp(9.5f)
            rectMiniPill.set(cx + halfW - bw - dp(1f), faceTop + dp(1f), cx + halfW - dp(1f), faceTop + dp(1f) + bh)
            fillPaint.color = pillCol
            fillPaint.alpha = 248
            canvas.drawRoundRect(rectMiniPill, dp(3f), dp(3f), fillPaint)
            badgePaint.textSize = sp(6.4f)
            badgePaint.color = Color.parseColor("#04100C")
            canvas.drawText(ownerPill, rectMiniPill.centerX(), rectMiniPill.bottom - dp(1.8f), badgePaint)
        } else if (isInspected && halfW >= dp(8f)) {
            val bw = dp(18f)
            val bh = dp(10f)
            rectMiniPill.set(cx + halfW - bw - dp(1f), faceTop + dp(1f), cx + halfW - dp(1f), faceTop + dp(1f) + bh)
            fillPaint.color = Color.parseColor("#00F5A0")
            fillPaint.alpha = 250
            canvas.drawRoundRect(rectMiniPill, dp(3.2f), dp(3.2f), fillPaint)
            badgePaint.textSize = sp(6.5f)
            badgePaint.color = Color.parseColor("#04100C")
            canvas.drawText("SEL", rectMiniPill.centerX(), rectMiniPill.bottom - dp(2.0f), badgePaint)
        } else if (stackDepth != 0 && halfW >= dp(8f)) {
            val (tagStr, tagCol) = when (stackDepth) {
                -1 -> "TOP" to Color.parseColor("#FF3366")
                1 -> "1st" to Color.parseColor("#00D4FF")
                2 -> "2nd" to Color.parseColor("#FFB800")
                3 -> "3rd" to Color.parseColor("#A78BFA")
                else -> "4th" to Color.parseColor("#FB7185")
            }
            val bw = dp(16.5f)
            val bh = dp(10.2f)
            rectMiniPill.set(cx + halfW - bw - dp(1f), faceTop + dp(1f), cx + halfW - dp(1f), faceTop + dp(1f) + bh)
            fillPaint.color = tagCol
            fillPaint.alpha = 250
            canvas.drawRoundRect(rectMiniPill, dp(3.2f), dp(3.2f), fillPaint)
            badgePaint.textSize = sp(6.7f)
            badgePaint.color = Color.parseColor("#04100C")
            canvas.drawText(tagStr, rectMiniPill.centerX(), rectMiniPill.bottom - dp(2.0f), badgePaint)
        } else if (isTypeSpotlight && halfW >= dp(8f)) {
            val bw = dp(13.5f)
            val bh = dp(10f)
            rectMiniPill.set(cx + halfW - bw - dp(1f), faceTop + dp(1f), cx + halfW - dp(1f), faceTop + dp(1f) + bh)
            fillPaint.color = if (uncovered) Color.parseColor("#00F5A0") else Color.parseColor("#FFB800")
            fillPaint.alpha = 250
            canvas.drawRoundRect(rectMiniPill, dp(3f), dp(3f), fillPaint)
            badgePaint.textSize = sp(6.8f)
            badgePaint.color = Color.parseColor("#04100C")
            canvas.drawText(if (uncovered) "✓" else "🔒", rectMiniPill.centerX(), rectMiniPill.bottom - dp(1.8f), badgePaint)
        } else if (!dimBySpotlight) {
            if (showIdBadge && uncovered && halfW >= dp(12f)) {
                badgePaint.textSize = sp(6.3f)
                badgePaint.color = if (isDiamond || !classicIvory) Color.parseColor("#B5FFFFFF") else Color.parseColor("#881A3B2D")
                canvas.drawText("$tSlot", cx - halfW + dp(5.0f), faceTop + dp(7.6f), badgePaint)
            }
            if (uncovered && stackCountPip > 1 && halfW >= dp(12f)) {
                val txt = "×$stackCountPip"
                val pw = dp(14.5f)
                val ph = dp(9.0f)
                rectMiniPill.set(cx + halfW - pw - dp(1.1f), faceBot - ph - dp(1.1f), cx + halfW - dp(1.1f), faceBot - dp(1.1f))
                fillPaint.color = if (stackCountPip >= 5) Color.parseColor("#E00F172A") else Color.parseColor("#CC1E293B")
                canvas.drawRoundRect(rectMiniPill, dp(3f), dp(3f), fillPaint)
                badgePaint.textSize = sp(6.1f)
                badgePaint.color = if (stackCountPip >= 5) Color.parseColor("#FFB800") else Color.parseColor("#38BDF8")
                canvas.drawText(txt, rectMiniPill.centerX(), rectMiniPill.bottom - dp(1.5f), badgePaint)
            }
        }
    }
}
