package com.alpaca.bot

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.random.Random

/**
 * Real-time 3D Extruded Crazy Alpaca Board Replica.
 * Renders exact (layer, row, col, type) stacks with extruded 3D side-walls, drop shadows,
 * X-Ray buried peek, live flying tile arcs into the 6-slot 3D tray, and neon particle bursts.
 * Zero heap allocations inside onDraw(); strictly pauses when hidden or backgrounded.
 */
class LiveBoard3DView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private class FlyingTile {
        var active = false
        var startX = 0f
        var startY = 0f
        var endX = 0f
        var endY = 0f
        var tileType = 1
        var startMs = 0L
        var durationMs = 260L
    }

    private class Spark {
        var active = false
        var x = 0f
        var y = 0f
        var vx = 0f
        var vy = 0f
        var radius = 3f
        var color = Color.CYAN
        var alpha = 255f
        var life = 0f
        var maxLife = 420f
    }

    private class Shockwave {
        var active = false
        var x = 0f
        var y = 0f
        var color = Color.CYAN
        var startMs = 0L
        var durationMs = 460L
        var maxR = 80f
    }

    private val dm = resources.displayMetrics
    private fun dp(v: Float): Float = v * dm.density
    private fun sp(v: Float): Float = v * dm.scaledDensity

    private var snap: LiveBoardSnapshot = LiveBoardSnapshot()
    private var sortedOrder: IntArray = IntArray(0)
    private var lastProcessedFxSeq: Long = 0L
    private var lastLoadedVersion: Long = -1L

    var is3DDepthEnabled: Boolean = true
        set(value) {
            field = value
            invalidate()
        }

    var isXRayEnabled: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    var onTileInspected: ((String) -> Unit)? = null

    private var inspectedIdx: Int = -1
    private var isWindowVis: Boolean = true
    private var frameAnim: ValueAnimator? = null
    private var lastTickMs: Long = 0L

    // Cached board-to-screen transform
    private var minCol = 0f
    private var minRow = 0f
    private var scalePx = 1f
    private var offsetX = 0f
    private var offsetY = 0f
    private var tileDrawW = 24f
    private var tileDrawH = 24f
    private var layerLiftX = 0f
    private var layerLiftY = 0f
    private var trayTopY = 0f
    private var traySlotW = 36f
    private var trayStartX = 0f

    // Pre-allocated animation pools (ZERO GC in onDraw!)
    private val flyers = Array(10) { FlyingTile() }
    private val sparks = Array(56) { Spark() }
    private val waves = Array(4) { Shockwave() }
    private val rng = Random(42)

    // Pre-allocated Paints & Rects
    private val rectMain = RectF()
    private val rectSide = RectF()
    private val rectShadow = RectF()
    private val rectRim = RectF()
    private val rectTray = RectF()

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
    private val emptyTitlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#E2E8F0")
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val emptySubPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#8FA0B5")
        textAlign = Paint.Align.CENTER
    }

    // 18 Distinct High-Contrast 3D Tile Themes (Face, SideWall, AccentRim, Glyph)
    private val faceColors = intArrayOf(
        Color.parseColor("#1D2A3A"), // 0 unused
        Color.parseColor("#0B3B49"), // 1 Diamond (Cyan-Mint)
        Color.parseColor("#11392B"), // 2 Clover
        Color.parseColor("#42191A"), // 3 Flame
        Color.parseColor("#442411"), // 4 Carrot
        Color.parseColor("#423612"), // 5 Corn
        Color.parseColor("#321946"), // 6 Grape
        Color.parseColor("#3D3212"), // 7 Bell
        Color.parseColor("#421833"), // 8 Yarn
        Color.parseColor("#183247"), // 9 Milk
        Color.parseColor("#382419"), // 10 Log
        Color.parseColor("#163940"), // 11 Glove
        Color.parseColor("#431823"), // 12 Mushroom
        Color.parseColor("#431919"), // 13 Apple
        Color.parseColor("#413410"), // 14 Sun
        Color.parseColor("#1D264C"), // 15 Bolt
        Color.parseColor("#451629"), // 16 Cherry
        Color.parseColor("#12394A"), // 17 Ice
        Color.parseColor("#372A11")  // 18 Star
    )
    private val sideColors = intArrayOf(
        Color.parseColor("#0D1520"),
        Color.parseColor("#051F28"),
        Color.parseColor("#081E17"),
        Color.parseColor("#260C0D"),
        Color.parseColor("#291307"),
        Color.parseColor("#261F07"),
        Color.parseColor("#1B0B28"),
        Color.parseColor("#241C07"),
        Color.parseColor("#260B1D"),
        Color.parseColor("#0A1B29"),
        Color.parseColor("#21130C"),
        Color.parseColor("#0B2024"),
        Color.parseColor("#270B12"),
        Color.parseColor("#270B0B"),
        Color.parseColor("#261D06"),
        Color.parseColor("#0E132B"),
        Color.parseColor("#290916"),
        Color.parseColor("#08202B"),
        Color.parseColor("#1F1707")
    )
    private val rimColors = intArrayOf(
        Color.parseColor("#64748B"),
        Color.parseColor("#00F5A0"), // 1 Diamond neon mint
        Color.parseColor("#34D399"),
        Color.parseColor("#FF5757"),
        Color.parseColor("#FB923C"),
        Color.parseColor("#FACC15"),
        Color.parseColor("#C084FC"),
        Color.parseColor("#FBBF24"),
        Color.parseColor("#F472B6"),
        Color.parseColor("#38BDF8"),
        Color.parseColor("#D97706"),
        Color.parseColor("#2DD4BF"),
        Color.parseColor("#FB7185"),
        Color.parseColor("#F87171"),
        Color.parseColor("#FDE047"),
        Color.parseColor("#818CF8"),
        Color.parseColor("#EC4899"),
        Color.parseColor("#22D3EE"),
        Color.parseColor("#F59E0B")
    )
    private val glyphs = arrayOf(
        "?", "💎", "🍀", "🔥", "🥕", "🌽", "🍇", "🔔", "🧶",
        "🥛", "🪵", "🧤", "🍄", "🍎", "🌻", "⚡", "🍒", "🧊", "⭐"
    )

    private fun typeSlot(t: Int): Int = if (t in 1..18) t else (1 + ((t - 1).coerceAtLeast(0) % 18))

    fun renderSnapshot(newSnap: LiveBoardSnapshot) {
        val boardChanged = (newSnap.blocks !== snap.blocks) || (newSnap.totalCount != snap.totalCount)
        snap = newSnap
        if (boardChanged) {
            inspectedIdx = -1
            lastProcessedFxSeq = 0L
            for (f in flyers) f.active = false
            for (s in sparks) s.active = false
            for (w in waves) w.active = false
            val n = newSnap.blocks.size
            sortedOrder = IntArray(n) { it }
            // Painter's algorithm sort: lowest layer first, then top-to-bottom row, left-to-right col
            val sorted = sortedOrder.sortedWith(
                compareBy<Int>({ newSnap.blocks[it].layer }, { newSnap.blocks[it].row }, { newSnap.blocks[it].col })
            )
            for (i in sorted.indices) sortedOrder[i] = sorted[i]
            computeTransform()
        }

        // Trigger visual FX for brand-new move events
        if (newSnap.version != lastLoadedVersion) {
            lastLoadedVersion = newSnap.version
            for (ev in newSnap.recentFx) {
                if (ev.seq <= lastProcessedFxSeq) continue
                lastProcessedFxSeq = ev.seq
                when (ev.kind) {
                    1 -> spawnFlyer(ev.blockIdx, ev.tileType, ev.targetSlot)
                    2 -> spawnTripletBurst(ev.targetSlot, ev.tileType)
                    3 -> spawnHotTimeBlast(ev.tileType)
                }
            }
        }

        syncAnimLoop()
        if (isWindowVis && visibility == VISIBLE) invalidate()
    }

    private fun computeTransform() {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val trayAreaH = dp(74f)
        trayTopY = h - trayAreaH
        val slotGap = dp(6f)
        traySlotW = ((w - dp(28f) - slotGap * 5f) / 6f).coerceIn(dp(34f), dp(52f))
        val totalTrayW = traySlotW * 6f + slotGap * 5f
        trayStartX = (w - totalTrayW) * 0.5f

        val blocks = snap.blocks
        if (blocks.isEmpty()) return

        var minC = Float.MAX_VALUE
        var maxC = -Float.MAX_VALUE
        var minR = Float.MAX_VALUE
        var maxR = -Float.MAX_VALUE
        for (b in blocks) {
            val c = b.col.toFloat()
            val r = b.row.toFloat()
            if (c < minC) minC = c
            if (c > maxC) maxC = c
            if (r < minR) minR = r
            if (r > maxR) maxR = r
        }
        val tw = snap.tileW.toFloat().coerceAtLeast(8f)
        val th = snap.tileH.toFloat().coerceAtLeast(8f)
        minCol = minC
        minRow = minR

        val spanW = (maxC - minC) + tw
        val spanH = (maxR - minR) + th
        val padX = dp(18f)
        val padTop = dp(18f) + (snap.maxLayer.coerceAtMost(10) * dp(2.2f))
        val padBot = dp(14f)
        val availW = (w - padX * 2f).coerceAtLeast(dp(80f))
        val availH = (trayTopY - padTop - padBot).coerceAtLeast(dp(120f))

        scalePx = min(availW / spanW, availH / spanH)
        tileDrawW = (tw * scalePx * 0.94f).coerceIn(dp(18f), dp(56f))
        tileDrawH = (th * scalePx * 1.12f).coerceIn(dp(20f), dp(60f))
        layerLiftX = if (is3DDepthEnabled) dp(1.1f) else 0f
        layerLiftY = if (is3DDepthEnabled) dp(2.6f) else 0f

        val contentW = spanW * scalePx
        val contentH = spanH * scalePx
        offsetX = (w - contentW) * 0.5f
        offsetY = padTop + (availH - contentH) * 0.5f
    }

    private fun blockCenterX(b: BlockInfo): Float {
        val lift = if (is3DDepthEnabled) b.layer * layerLiftX else 0f
        return offsetX + (b.col - minCol) * scalePx + tileDrawW * 0.5f - lift
    }

    private fun blockCenterY(b: BlockInfo): Float {
        val lift = if (is3DDepthEnabled) b.layer * layerLiftY else 0f
        return offsetY + (b.row - minRow) * scalePx + tileDrawH * 0.5f - lift
    }

    private fun traySlotCenterX(slot: Int): Float {
        val gap = dp(6f)
        return trayStartX + slot.coerceIn(0, 5) * (traySlotW + gap) + traySlotW * 0.5f
    }

    private fun traySlotCenterY(): Float = trayTopY + dp(38f)

    private fun spawnFlyer(blockIdx: Int, tileType: Int, targetSlot: Int) {
        if (blockIdx !in snap.blocks.indices || width <= 0) return
        val b = snap.blocks[blockIdx]
        val slot = flyers.firstOrNull { !it.active } ?: flyers[0]
        slot.active = true
        slot.startX = blockCenterX(b)
        slot.startY = blockCenterY(b)
        slot.endX = traySlotCenterX(targetSlot)
        slot.endY = traySlotCenterY()
        slot.tileType = tileType
        slot.startMs = System.currentTimeMillis()
        slot.durationMs = 240L
        spawnBurstAt(slot.startX, slot.startY, rimColors[typeSlot(tileType)], count = 6, speed = dp(2.4f))
    }

    private fun spawnTripletBurst(targetSlot: Int, tileType: Int) {
        if (width <= 0) return
        val cx = traySlotCenterX(targetSlot)
        val cy = traySlotCenterY()
        val col = rimColors[typeSlot(tileType)]
        spawnBurstAt(cx, cy, col, count = 18, speed = dp(4.2f))
        spawnShockwave(cx, cy, col, maxR = dp(64f))
    }

    private fun spawnHotTimeBlast(tileType: Int) {
        if (width <= 0) return
        val col = Color.parseColor("#00F5A0")
        val cx = width * 0.5f
        val cy = trayTopY * 0.5f
        spawnBurstAt(cx, cy, col, count = 28, speed = dp(6.0f))
        spawnShockwave(cx, cy, col, maxR = width * 0.48f)
    }

    private fun spawnBurstAt(cx: Float, cy: Float, color: Int, count: Int, speed: Float) {
        var spawned = 0
        for (s in sparks) {
            if (spawned >= count) break
            if (!s.active) {
                val ang = rng.nextDouble() * Math.PI * 2.0
                val spd = speed * (0.45f + rng.nextFloat() * 0.85f)
                s.active = true
                s.x = cx
                s.y = cy
                s.vx = (cos(ang) * spd).toFloat()
                s.vy = (sin(ang) * spd).toFloat()
                s.radius = dp(2.0f + rng.nextFloat() * 2.4f)
                s.color = color
                s.alpha = 255f
                s.life = 0f
                s.maxLife = 320f + rng.nextFloat() * 240f
                spawned++
            }
        }
    }

    private fun spawnShockwave(cx: Float, cy: Float, color: Int, maxR: Float) {
        val sw = waves.firstOrNull { !it.active } ?: waves[0]
        sw.active = true
        sw.x = cx
        sw.y = cy
        sw.color = color
        sw.startMs = System.currentTimeMillis()
        sw.durationMs = 420L
        sw.maxR = maxR
    }

    private fun hasActiveFx(): Boolean {
        for (f in flyers) if (f.active) return true
        for (s in sparks) if (s.active) return true
        for (w in waves) if (w.active) return true
        return false
    }

    private fun syncAnimLoop() {
        val shouldRun = isWindowVis && visibility == VISIBLE && hasActiveFx()
        if (shouldRun) {
            if (frameAnim?.isRunning == true) return
            lastTickMs = System.currentTimeMillis()
            frameAnim = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 1000L
                repeatCount = ValueAnimator.INFINITE
                interpolator = LinearInterpolator()
                addUpdateListener {
                    stepParticles()
                    invalidate()
                    if (!hasActiveFx()) {
                        stopAnimLoop()
                    }
                }
                start()
            }
        } else {
            stopAnimLoop()
        }
    }

    private fun stopAnimLoop() {
        frameAnim?.cancel()
        frameAnim = null
    }

    private fun stepParticles() {
        val now = System.currentTimeMillis()
        val dt = (now - lastTickMs).coerceIn(1L, 40L).toFloat()
        lastTickMs = now
        val scale = dt / 16.6f

        for (f in flyers) {
            if (f.active && now - f.startMs >= f.durationMs) {
                f.active = false
            }
        }
        for (s in sparks) {
            if (!s.active) continue
            s.life += dt
            if (s.life >= s.maxLife) {
                s.active = false
                continue
            }
            s.x += s.vx * scale
            s.y += s.vy * scale
            s.vx *= 0.94f
            s.vy = s.vy * 0.94f + dp(0.08f) * scale
            s.alpha = ((1f - s.life / s.maxLife) * 255f).coerceIn(0f, 255f)
        }
        for (w in waves) {
            if (w.active && now - w.startMs >= w.durationMs) {
                w.active = false
            }
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        computeTransform()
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
        super.onDetachedFromWindow()
    }

    private fun isUncovered(idx: Int): Boolean {
        if (idx !in snap.covers.indices) return true
        val cov = snap.covers[idx]
        for (c in cov) {
            if (c in snap.removed.indices && !snap.removed[c]) return false
        }
        return true
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.action == MotionEvent.ACTION_UP && snap.blocks.isNotEmpty()) {
            val tx = event.x
            val ty = event.y
            // Hit-test topmost drawn tile first (reverse painter order!)
            for (k in sortedOrder.lastIndex downTo 0) {
                val idx = sortedOrder[k]
                if (idx in snap.removed.indices && snap.removed[idx]) continue
                val b = snap.blocks[idx]
                val cx = blockCenterX(b)
                val cy = blockCenterY(b)
                if (tx >= cx - tileDrawW * 0.5f && tx <= cx + tileDrawW * 0.5f &&
                    ty >= cy - tileDrawH * 0.5f && ty <= cy + tileDrawH * 0.5f
                ) {
                    inspectedIdx = idx
                    val under = snap.coveredBy.getOrNull(idx)
                        ?.filter { it in snap.removed.indices && !snap.removed[it] }
                        ?.take(3)
                        ?.map { glyphs[typeSlot(snap.blocks[it].type)] }
                        ?: emptyList()
                    val g = glyphs[typeSlot(b.type)]
                    val stateTxt = if (isUncovered(idx)) "OPEN" else "LOCKED"
                    val info = if (under.isNotEmpty()) {
                        "L${b.layer} $g (T${b.type}) • $stateTxt • Below: ${under.joinToString(" ")}"
                    } else {
                        "L${b.layer} $g (T${b.type}) • $stateTxt • Base layer"
                    }
                    onTileInspected?.invoke(info)
                    invalidate()
                    return true
                }
            }
        }
        return true
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val blocks = snap.blocks
        if (blocks.isEmpty()) {
            // Empty Standby Radar State
            val cy = h * 0.44f
            strokePaint.color = Color.parseColor("#243347")
            strokePaint.strokeWidth = dp(1.5f)
            canvas.drawCircle(w * 0.5f, cy, dp(52f), strokePaint)
            strokePaint.color = Color.parseColor("#3000D4FF")
            canvas.drawCircle(w * 0.5f, cy, dp(34f), strokePaint)
            emptyTitlePaint.textSize = sp(15f)
            canvas.drawText("3D LIVE BOARD STANDBY", w * 0.5f, cy + dp(82f), emptyTitlePaint)
            emptySubPaint.textSize = sp(12f)
            canvas.drawText("Start a match or tap '▶ Preview 3D' above", w * 0.5f, cy + dp(102f), emptySubPaint)
            drawTrayDock(canvas)
            return
        }

        val depthWall = if (is3DDepthEnabled) dp(4.5f) else dp(1.5f)
        val corner = dp(6.5f)
        glyphPaint.textSize = (tileDrawH * 0.52f).coerceIn(sp(11f), sp(22f))

        // 1. Draw all remaining blocks in exact 3D Painter's Order (bottom layers -> top layers)
        for (k in sortedOrder.indices) {
            val idx = sortedOrder[k]
            if (idx in snap.removed.indices && snap.removed[idx]) continue
            val b = blocks[idx]
            val uncovered = isUncovered(idx)
            val cx = blockCenterX(b)
            val cy = blockCenterY(b)
            val halfW = tileDrawW * 0.5f
            val halfH = tileDrawH * 0.5f
            val tSlot = typeSlot(b.type)

            // Cast drop shadow onto lower layers
            if (is3DDepthEnabled) {
                rectShadow.set(cx - halfW + dp(2f), cy - halfH + depthWall + dp(2f), cx + halfW + dp(3f), cy + halfH + depthWall + dp(3.5f))
                fillPaint.color = if (uncovered) Color.parseColor("#66000000") else Color.parseColor("#38000000")
                canvas.drawRoundRect(rectShadow, corner, corner, fillPaint)
            }

            // 3D Extruded Side-Wall Block
            rectSide.set(cx - halfW, cy - halfH + depthWall, cx + halfW, cy + halfH + depthWall)
            fillPaint.color = sideColors[tSlot]
            fillPaint.alpha = if (uncovered) 255 else if (isXRayEnabled) 155 else 190
            canvas.drawRoundRect(rectSide, corner, corner, fillPaint)

            // Main Top Face
            rectMain.set(cx - halfW, cy - halfH, cx + halfW, cy + halfH)
            fillPaint.color = faceColors[tSlot]
            fillPaint.alpha = if (uncovered) 255 else if (isXRayEnabled) 165 else 210
            canvas.drawRoundRect(rectMain, corner, corner, fillPaint)

            // Specular highlight / Rim border
            val isInspected = (idx == inspectedIdx)
            strokePaint.strokeWidth = if (isInspected) dp(2.2f) else if (uncovered) dp(1.3f) else dp(0.8f)
            strokePaint.color = if (isInspected) Color.WHITE else rimColors[tSlot]
            strokePaint.alpha = if (isInspected) 255 else if (uncovered) 235 else if (isXRayEnabled) 140 else 85
            canvas.drawRoundRect(rectMain, corner, corner, strokePaint)

            // Tile Icon Glyph
            val showGlyph = uncovered || isXRayEnabled || b.layer >= snap.maxLayer - 1
            if (showGlyph) {
                glyphPaint.alpha = if (uncovered) 255 else if (isXRayEnabled) 190 else 95
                val textY = cy - (glyphPaint.descent() + glyphPaint.ascent()) * 0.5f
                canvas.drawText(glyphs[tSlot], cx, textY, glyphPaint)
            }

            // Darken buried tiles slightly unless X-Ray is ON
            if (!uncovered && !isXRayEnabled) {
                fillPaint.color = Color.parseColor("#7805070B")
                canvas.drawRoundRect(rectMain, corner, corner, fillPaint)
            }
        }

        // 2. Draw Live 6-Slot 3D Tray Dock
        drawTrayDock(canvas)

        // 3. Draw Flying 3D Tiles curving from Stack -> Tray
        val now = System.currentTimeMillis()
        for (f in flyers) {
            if (!f.active) continue
            val u = ((now - f.startMs).toFloat() / f.durationMs.toFloat()).coerceIn(0f, 1f)
            val ease = 1f - (1f - u) * (1f - u)
            val fx = f.startX + (f.endX - f.startX) * ease
            val arcLift = sin(u * Math.PI).toFloat() * dp(34f)
            val fy = f.startY + (f.endY - f.startY) * ease - arcLift
            val sc = 1.0f + sin(u * Math.PI).toFloat() * 0.25f
            val hw = tileDrawW * 0.5f * sc
            val hh = tileDrawH * 0.5f * sc
            val ts = typeSlot(f.tileType)

            rectMain.set(fx - hw, fy - hh, fx + hw, fy + hh)
            fillPaint.color = faceColors[ts]
            fillPaint.alpha = 255
            canvas.drawRoundRect(rectMain, corner, corner, fillPaint)
            strokePaint.color = rimColors[ts]
            strokePaint.alpha = 255
            strokePaint.strokeWidth = dp(2.0f)
            canvas.drawRoundRect(rectMain, corner, corner, strokePaint)
            glyphPaint.alpha = 255
            val ty = fy - (glyphPaint.descent() + glyphPaint.ascent()) * 0.5f
            canvas.drawText(glyphs[ts], fx, ty, glyphPaint)
        }

        // 4. Draw Expanding Shockwave Rings
        for (sw in waves) {
            if (!sw.active) continue
            val u = ((now - sw.startMs).toFloat() / sw.durationMs.toFloat()).coerceIn(0f, 1f)
            val r = sw.maxR * u
            strokePaint.color = sw.color
            strokePaint.alpha = ((1f - u) * 220f).toInt().coerceIn(0, 255)
            strokePaint.strokeWidth = dp(2.8f) * (1f - u * 0.5f)
            canvas.drawCircle(sw.x, sw.y, r, strokePaint)
        }

        // 5. Draw Pre-Allocated Spark Particles
        for (s in sparks) {
            if (!s.active) continue
            fillPaint.color = s.color
            fillPaint.alpha = s.alpha.toInt().coerceIn(0, 255)
            canvas.drawCircle(s.x, s.y, s.radius, fillPaint)
        }
    }

    private fun drawTrayDock(canvas: Canvas) {
        val w = width.toFloat()
        val dockPad = dp(10f)
        rectTray.set(dockPad, trayTopY + dp(4f), w - dockPad, height - dp(6f))
        fillPaint.color = Color.parseColor("#E60B121C")
        canvas.drawRoundRect(rectTray, dp(18f), dp(18f), fillPaint)
        strokePaint.color = if (snap.trayTypes.size >= 5) Color.parseColor("#BBFF3366") else Color.parseColor("#4400D4FF")
        strokePaint.strokeWidth = dp(1.2f)
        canvas.drawRoundRect(rectTray, dp(18f), dp(18f), strokePaint)

        badgePaint.textSize = sp(9.0f)
        badgePaint.color = Color.parseColor("#7D8FA6")
        canvas.drawText("LIVE 6-SLOT TRAY (${snap.trayTypes.size}/6)", w * 0.5f, trayTopY + dp(15.5f), badgePaint)

        val gap = dp(6f)
        val slotH = dp(40f)
        val slotTop = trayTopY + dp(20f)
        val corner = dp(9f)
        glyphPaint.textSize = sp(17f)

        for (i in 0 until 6) {
            val sx = trayStartX + i * (traySlotW + gap)
            rectRim.set(sx, slotTop, sx + traySlotW, slotTop + slotH)
            if (i < snap.trayTypes.size) {
                val ts = typeSlot(snap.trayTypes[i])
                rectSide.set(sx, slotTop + dp(2.5f), sx + traySlotW, slotTop + slotH + dp(2.5f))
                fillPaint.color = sideColors[ts]
                fillPaint.alpha = 255
                canvas.drawRoundRect(rectSide, corner, corner, fillPaint)

                fillPaint.color = faceColors[ts]
                canvas.drawRoundRect(rectRim, corner, corner, fillPaint)

                strokePaint.color = rimColors[ts]
                strokePaint.alpha = 240
                strokePaint.strokeWidth = dp(1.4f)
                canvas.drawRoundRect(rectRim, corner, corner, strokePaint)

                glyphPaint.alpha = 255
                val ty = slotTop + slotH * 0.5f - (glyphPaint.descent() + glyphPaint.ascent()) * 0.5f
                canvas.drawText(glyphs[ts], sx + traySlotW * 0.5f, ty, glyphPaint)
            } else {
                fillPaint.color = Color.parseColor("#111924")
                fillPaint.alpha = 255
                canvas.drawRoundRect(rectRim, corner, corner, fillPaint)
                strokePaint.color = Color.parseColor("#243244")
                strokePaint.strokeWidth = dp(1f)
                canvas.drawRoundRect(rectRim, corner, corner, strokePaint)
            }
        }
    }
}
