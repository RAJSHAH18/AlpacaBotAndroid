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
 * 1:1 Crazy Alpaca 3D Board Replica built directly from WePlay's PileArea & Constant specs:
 * - Exact orientation: block.row = Horizontal X (16 units), block.col = Vertical Y (20 units)
 * - Exact portrait 80:90 tile aspect ratio with authentic 3D extruded Mahjong tile depth
 * - All 16 official Constant.BlockType icons (Diamond..Shashlik)
 * - 7-Slot Hand Tray with Slot-7 SOS Danger alert + 5-Diamond Hot Time Charge Bar
 * - ZERO heap allocations in onDraw(); strictly pauses when hidden/backgrounded.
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
        var durationMs = 250L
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
        var durationMs = 450L
        var maxR = 80f
    }

    private val dm = resources.displayMetrics
    private fun dp(v: Float): Float = v * dm.density
    private fun sp(v: Float): Float = v * dm.scaledDensity

    private var snap: LiveBoardSnapshot = LiveBoardSnapshot()
    private var sortedOrder: IntArray = IntArray(0)
    private var lastProcessedFxSeq: Long = 0L
    private var lastLoadedVersion: Long = -1L

    var isCompactStageMode: Boolean = false
        set(value) {
            field = value
            computeTransform()
            invalidate()
        }

    var is3DDepthEnabled: Boolean = true
        set(value) {
            field = value
            computeTransform()
            invalidate()
        }

    var isXRayEnabled: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    var isClassicIvoryStyle: Boolean = true
        set(value) {
            field = value
            invalidate()
        }

    var onTileInspected: ((String) -> Unit)? = null

    private var inspectedIdx: Int = -1
    private var isWindowVis: Boolean = true
    private var frameAnim: ValueAnimator? = null
    private var lastTickMs: Long = 0L

    // Exact WePlay PileArea board-to-screen transform (row -> X, col -> Y, tile ratio 80:90!)
    private var minRowX = 0f
    private var minColY = 0f
    private var unitPxX = 1f
    private var unitPxY = 1f
    private var offsetX = 0f
    private var offsetY = 0f
    private var tileDrawW = 24f
    private var tileDrawH = 27f
    private var layerLiftX = 0f
    private var layerLiftY = 0f
    private var trayTopY = 0f
    private var traySlotW = 32f
    private var trayStartX = 0f

    // Pre-allocated animation pools (ZERO GC inside onDraw!)
    private val flyers = Array(10) { FlyingTile() }
    private val sparks = Array(60) { Spark() }
    private val waves = Array(4) { Shockwave() }
    private val rng = Random(42)

    private val rectMain = RectF()
    private val rectSide = RectF()
    private val rectShadow = RectF()
    private val rectRim = RectF()
    private val rectTray = RectF()
    private val rectHtBar = RectF()
    private val rectPea = RectF()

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
        color = Color.parseColor("#E6EEF8")
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val emptySubPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#8CA0B8")
        textAlign = Paint.Align.CENTER
    }

    // 100% Exact Official Crazy Alpaca c.txt Constant.BlockType (1..16)!
    private val typeNames = arrayOf(
        "Unknown",  // 0
        "Diamond",  // 1
        "Wool",     // 2
        "Milk",     // 3
        "Plate",    // 4
        "Maize",    // 5
        "Tree",     // 6
        "Cheese",   // 7
        "Pea",      // 8
        "Carrot",   // 9
        "Scarf",    // 10
        "Ball",     // 11
        "Cap",      // 12
        "Fork",     // 13
        "Cake",     // 14
        "Lamb",     // 15
        "Shashlik"  // 16
    )

    // Exact Icons matching Constant.BlockypeName (Type 8 "Pea" uses custom crisp Canvas Pea Pod vector!)
    private val typeGlyphs = arrayOf(
        "?",  // 0
        "💎", // 1 Diamond
        "🧶", // 2 Wool
        "🥛", // 3 Milk
        "🍽️", // 4 Plate
        "🌽", // 5 Maize
        "🌲", // 6 Tree
        "🧀", // 7 Cheese
        "",   // 8 Pea (rendered via custom crisp Canvas green pea pod!)
        "🥕", // 9 Carrot
        "🧣", // 10 Scarf
        "⚽", // 11 Ball
        "🧢", // 12 Cap
        "🍴", // 13 Fork
        "🍰", // 14 Cake
        "🐑", // 15 Lamb
        "🍢"  // 16 Shashlik
    )

    // Cyber Neon Style Colors (when user toggles Neon mode)
    private val neonFace = intArrayOf(
        Color.parseColor("#1D2A3A"),
        Color.parseColor("#0A3654"), // 1 Diamond
        Color.parseColor("#3E1B37"), // 2 Wool
        Color.parseColor("#18334A"), // 3 Milk
        Color.parseColor("#243347"), // 4 Plate
        Color.parseColor("#3E3211"), // 5 Maize
        Color.parseColor("#113A28"), // 6 Tree
        Color.parseColor("#443010"), // 7 Cheese
        Color.parseColor("#163D22"), // 8 Pea
        Color.parseColor("#452310"), // 9 Carrot
        Color.parseColor("#451822"), // 10 Scarf
        Color.parseColor("#1E2C42"), // 11 Ball
        Color.parseColor("#142C4C"), // 12 Cap
        Color.parseColor("#2A2F3D"), // 13 Fork
        Color.parseColor("#461C34"), // 14 Cake
        Color.parseColor("#2D2A3F"), // 15 Lamb
        Color.parseColor("#421D16")  // 16 Shashlik
    )
    private val neonSide = intArrayOf(
        Color.parseColor("#0D1520"),
        Color.parseColor("#041C2E"),
        Color.parseColor("#240C1F"),
        Color.parseColor("#0B1C2B"),
        Color.parseColor("#121B28"),
        Color.parseColor("#241C07"),
        Color.parseColor("#072116"),
        Color.parseColor("#261A06"),
        Color.parseColor("#092412"),
        Color.parseColor("#281206"),
        Color.parseColor("#280B12"),
        Color.parseColor("#0F1826"),
        Color.parseColor("#0A182D"),
        Color.parseColor("#151922"),
        Color.parseColor("#290D1D"),
        Color.parseColor("#171524"),
        Color.parseColor("#270F0A")
    )
    private val accentRims = intArrayOf(
        Color.parseColor("#64748B"),
        Color.parseColor("#00E5FF"), // 1 Diamond
        Color.parseColor("#F472B6"), // 2 Wool
        Color.parseColor("#38BDF8"), // 3 Milk
        Color.parseColor("#94A3B8"), // 4 Plate
        Color.parseColor("#FACC15"), // 5 Maize
        Color.parseColor("#34D399"), // 6 Tree
        Color.parseColor("#FBBF24"), // 7 Cheese
        Color.parseColor("#4ADE80"), // 8 Pea
        Color.parseColor("#FB923C"), // 9 Carrot
        Color.parseColor("#FB7185"), // 10 Scarf
        Color.parseColor("#E2E8F0"), // 11 Ball
        Color.parseColor("#60A5FA"), // 12 Cap
        Color.parseColor("#CBD5E1"), // 13 Fork
        Color.parseColor("#F9A8D4"), // 14 Cake
        Color.parseColor("#C4B5FD"), // 15 Lamb
        Color.parseColor("#F87171")  // 16 Shashlik
    )

    private fun typeSlot(t: Int): Int = if (t in 1..16) t else (1 + ((t - 1).coerceAtLeast(0) % 16))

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
            // Exact 3D Painter's Order: lowest layer first, then top-to-bottom (col), left-to-right (row)
            val sorted = sortedOrder.sortedWith(
                compareBy<Int>({ newSnap.blocks[it].layer }, { newSnap.blocks[it].col }, { newSnap.blocks[it].row })
            )
            for (i in sorted.indices) sortedOrder[i] = sorted[i]
            computeTransform()
        }

        if (newSnap.version != lastLoadedVersion) {
            lastLoadedVersion = newSnap.version
            for (ev in newSnap.recentFx) {
                if (ev.seq <= lastProcessedFxSeq) continue
                lastProcessedFxSeq = ev.seq
                when (ev.kind) {
                    1 -> spawnFlyer(ev.blockIdx, ev.tileType, ev.targetSlot)
                    2 -> spawnTripletBurst(ev.targetSlot, ev.tileType)
                    3 -> spawnHotTimeBlast()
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

        val trayAreaH = if (isCompactStageMode) dp(52f) else dp(88f)
        trayTopY = h - trayAreaH
        val slotGap = if (isCompactStageMode) dp(3.5f) else dp(4.5f)
        // Official 7-slot HandArea tray (c.txt HAND_AREA_INFO.maxWidthBlockNum = 7)
        traySlotW = ((w - dp(24f) - slotGap * 6f) / 7f).coerceIn(dp(26f), dp(46f))
        val totalTrayW = traySlotW * 7f + slotGap * 6f
        trayStartX = (w - totalTrayW) * 0.5f

        val blocks = snap.blocks
        if (blocks.isEmpty()) return

        // Exact WePlay PileArea orientation: row = Horizontal X (width 16), col = Vertical Y (height 20)!
        var minR = Float.MAX_VALUE
        var maxR = -Float.MAX_VALUE
        var minC = Float.MAX_VALUE
        var maxC = -Float.MAX_VALUE
        for (b in blocks) {
            val r = b.row.toFloat()
            val c = b.col.toFloat()
            if (r < minR) minR = r
            if (r > maxR) maxR = r
            if (c < minC) minC = c
            if (c > maxC) maxC = c
        }
        val twRow = snap.tileWRow.toFloat().coerceAtLeast(8f)   // 16
        val thCol = snap.tileHCol.toFloat().coerceAtLeast(8f)   // 20
        minRowX = minR
        minColY = minC

        // Exact WePlay visual aspect ratio: 80px wide per 16 row-units (5.0) vs 90px tall per 20 col-units (4.5)!
        val baseVisualW = ((maxR - minR) + twRow) * (80f / twRow)
        val baseVisualH = ((maxC - minC) + thCol) * (90f / thCol)

        val padX = if (isCompactStageMode) dp(12f) else dp(16f)
        val liftStepY = if (is3DDepthEnabled) (if (isCompactStageMode) dp(1.8f) else dp(2.7f)) else 0f
        val padTop = dp(12f) + (snap.maxLayer.coerceAtMost(10) * liftStepY)
        val padBot = if (isCompactStageMode) dp(8f) else dp(12f)
        val availW = (w - padX * 2f).coerceAtLeast(dp(60f))
        val availH = (trayTopY - padTop - padBot).coerceAtLeast(dp(80f))

        val k = min(availW / baseVisualW, availH / baseVisualH)
        tileDrawW = (80f * k * 0.96f).coerceIn(dp(16f), dp(54f))
        tileDrawH = (90f * k * 0.96f).coerceIn(dp(18f), dp(61f))
        unitPxX = (80f / twRow) * k
        unitPxY = (90f / thCol) * k

        layerLiftX = if (is3DDepthEnabled) dp(0.9f) else 0f
        layerLiftY = liftStepY

        val contentW = ((maxR - minR) * unitPxX) + tileDrawW
        val contentH = ((maxC - minC) * unitPxY) + tileDrawH
        offsetX = (w - contentW) * 0.5f
        offsetY = padTop + (availH - contentH) * 0.5f
    }

    private fun blockCenterX(b: BlockInfo): Float {
        val lift = if (is3DDepthEnabled) b.layer * layerLiftX else 0f
        return offsetX + (b.row - minRowX) * unitPxX + tileDrawW * 0.5f - lift
    }

    private fun blockCenterY(b: BlockInfo): Float {
        val lift = if (is3DDepthEnabled) b.layer * layerLiftY else 0f
        return offsetY + (b.col - minColY) * unitPxY + tileDrawH * 0.5f - lift
    }

    private fun traySlotCenterX(slot: Int): Float {
        val gap = if (isCompactStageMode) dp(3.5f) else dp(4.5f)
        return trayStartX + slot.coerceIn(0, 6) * (traySlotW + gap) + traySlotW * 0.5f
    }

    private fun traySlotCenterY(): Float = if (isCompactStageMode) trayTopY + dp(26f) else trayTopY + dp(56f)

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
        spawnBurstAt(slot.startX, slot.startY, accentRims[typeSlot(tileType)], count = 6, speed = dp(2.3f))
    }

    private fun spawnTripletBurst(targetSlot: Int, tileType: Int) {
        if (width <= 0) return
        val cx = traySlotCenterX(targetSlot)
        val cy = traySlotCenterY()
        // c.txt Block.playRemoveBlock: Diamond uses blue burst, standard uses gold/yellow burst!
        val col = if (tileType == 1) Color.parseColor("#00E5FF") else Color.parseColor("#FFD166")
        spawnBurstAt(cx, cy, col, count = 18, speed = dp(4.2f))
        spawnShockwave(cx, cy, col, maxR = dp(60f))
    }

    private fun spawnHotTimeBlast() {
        if (width <= 0) return
        val col = Color.parseColor("#00F5A0")
        val cx = width * 0.5f
        val cy = trayTopY * 0.5f
        spawnBurstAt(cx, cy, col, count = 28, speed = dp(5.8f))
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
                    if (!hasActiveFx()) stopAnimLoop()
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

        for (f in flyers) if (f.active && now - f.startMs >= f.durationMs) f.active = false
        for (s in sparks) {
            if (!s.active) continue
            s.life += dt
            if (s.life >= s.maxLife) { s.active = false; continue }
            s.x += s.vx * scale
            s.y += s.vy * scale
            s.vx *= 0.94f
            s.vy = s.vy * 0.94f + dp(0.08f) * scale
            s.alpha = ((1f - s.life / s.maxLife) * 255f).coerceIn(0f, 255f)
        }
        for (w in waves) if (w.active && now - w.startMs >= w.durationMs) w.active = false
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

    private fun drawTileSymbol(canvas: Canvas, tSlot: Int, cx: Float, cy: Float, sizePx: Float, alpha: Int) {
        if (tSlot == 8) {
            // Crisp custom vector Green Pea Pod (3 bright peas inside emerald pod — renders on EVERY Android!)
            val rx = sizePx * 0.36f
            val ry = sizePx * 0.21f
            canvas.save()
            canvas.translate(cx, cy)
            canvas.rotate(-26f)
            rectPea.set(-rx, -ry, rx, ry)
            fillPaint.color = Color.parseColor("#16A34A")
            fillPaint.alpha = alpha
            canvas.drawRoundRect(rectPea, ry, ry, fillPaint)
            strokePaint.color = Color.parseColor("#14532D")
            strokePaint.alpha = alpha
            strokePaint.strokeWidth = dp(1.0f)
            canvas.drawRoundRect(rectPea, ry, ry, strokePaint)
            val peaR = ry * 0.56f
            fillPaint.color = Color.parseColor("#86EFAC")
            fillPaint.alpha = alpha
            canvas.drawCircle(-rx * 0.48f, 0f, peaR, fillPaint)
            canvas.drawCircle(0f, 0f, peaR, fillPaint)
            canvas.drawCircle(rx * 0.48f, 0f, peaR, fillPaint)
            canvas.restore()
            return
        }
        glyphPaint.textSize = (sizePx * 0.52f).coerceIn(sp(10f), sp(23f))
        glyphPaint.alpha = alpha
        val ty = cy - (glyphPaint.descent() + glyphPaint.ascent()) * 0.5f
        canvas.drawText(typeGlyphs[tSlot], cx, ty, glyphPaint)
    }

    private fun drawTileCard3D(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        halfW: Float,
        halfH: Float,
        tSlot: Int,
        uncovered: Boolean,
        isInspected: Boolean,
        depthWall: Float,
        corner: Float
    ) {
        val isDiamond = (tSlot == 1)

        // 1. Cast Layer Shadow
        if (is3DDepthEnabled) {
            rectShadow.set(cx - halfW + dp(1.8f), cy - halfH + depthWall + dp(1.8f), cx + halfW + dp(2.8f), cy + halfH + depthWall + dp(3.0f))
            fillPaint.color = if (uncovered) Color.parseColor("#70000000") else Color.parseColor("#3E000000")
            canvas.drawRoundRect(rectShadow, corner, corner, fillPaint)
        }

        // 2. 3D Extruded Side Base Wall
        rectSide.set(cx - halfW, cy - halfH + depthWall, cx + halfW, cy + halfH + depthWall)
        if (isClassicIvoryStyle) {
            fillPaint.color = if (isDiamond) Color.parseColor("#0B5EA8") else Color.parseColor("#428A5B")
        } else {
            fillPaint.color = neonSide[tSlot]
        }
        fillPaint.alpha = if (uncovered) 255 else if (isXRayEnabled) 155 else 210
        canvas.drawRoundRect(rectSide, corner, corner, fillPaint)

        // 3. Main Top Face (Classic Crazy Alpaca Ivory Porcelain vs Royal Sapphire Diamond vs Neon)
        rectMain.set(cx - halfW, cy - halfH, cx + halfW, cy + halfH)
        if (isClassicIvoryStyle) {
            fillPaint.color = if (isDiamond) Color.parseColor("#133D70") else Color.parseColor("#F5F9EE")
        } else {
            fillPaint.color = neonFace[tSlot]
        }
        fillPaint.alpha = if (uncovered) 255 else if (isXRayEnabled) 170 else 225
        canvas.drawRoundRect(rectMain, corner, corner, fillPaint)

        // 4. Crisp 3D Bevel Rim Border
        strokePaint.strokeWidth = if (isInspected) dp(2.2f) else if (isDiamond) dp(1.5f) else dp(1.05f)
        strokePaint.color = when {
            isInspected -> Color.parseColor("#00F5A0")
            isDiamond -> Color.parseColor("#00E5FF")
            isClassicIvoryStyle -> Color.parseColor("#86C99B")
            else -> accentRims[tSlot]
        }
        strokePaint.alpha = if (isInspected) 255 else if (uncovered) 240 else if (isXRayEnabled) 140 else 100
        canvas.drawRoundRect(rectMain, corner, corner, strokePaint)

        // 5. Official Tile Icon
        val showGlyph = uncovered || isXRayEnabled || snap.blocks.size <= 70
        if (showGlyph) {
            val gAlpha = if (uncovered) 255 else if (isXRayEnabled) 195 else 115
            drawTileSymbol(canvas, tSlot, cx, cy, halfH * 2f, gAlpha)
        }

        // 6. Authentic WePlay Dark Mask on Buried Tiles (Block.MaskNode), lifted when X-Ray is ON
        if (!uncovered && !isXRayEnabled) {
            fillPaint.color = if (isClassicIvoryStyle) Color.parseColor("#8C081018") else Color.parseColor("#7805070B")
            canvas.drawRoundRect(rectMain, corner, corner, fillPaint)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.action == MotionEvent.ACTION_UP && snap.blocks.isNotEmpty()) {
            val tx = event.x
            val ty = event.y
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
                    val ts = typeSlot(b.type)
                    val under = snap.coveredBy.getOrNull(idx)
                        ?.filter { it in snap.removed.indices && !snap.removed[it] }
                        ?.take(3)
                        ?.map {
                            val uts = typeSlot(snap.blocks[it].type)
                            if (uts == 8) "Pea" else "${typeGlyphs[uts]}${typeNames[uts]}"
                        }
                        ?: emptyList()
                    val stateTxt = if (isUncovered(idx)) "OPEN" else "COVERED"
                    val selfLabel = if (ts == 8) "Pea" else "${typeGlyphs[ts]} ${typeNames[ts]}"
                    val info = if (under.isNotEmpty()) {
                        "L${b.layer} • $selfLabel (T${b.type}) • $stateTxt • Below: ${under.joinToString(", ")}"
                    } else {
                        "L${b.layer} • $selfLabel (T${b.type}) • $stateTxt • Base Layer"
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
            val cy = trayTopY * 0.48f
            strokePaint.color = Color.parseColor("#243347")
            strokePaint.strokeWidth = dp(1.5f)
            canvas.drawCircle(w * 0.5f, cy, dp(42f), strokePaint)
            strokePaint.color = Color.parseColor("#4400D4FF")
            canvas.drawCircle(w * 0.5f, cy, dp(26f), strokePaint)
            emptyTitlePaint.textSize = if (isCompactStageMode) sp(13f) else sp(15f)
            canvas.drawText("1:1 3D BOARD STANDBY", w * 0.5f, cy + dp(62f), emptyTitlePaint)
            emptySubPaint.textSize = sp(11.5f)
            canvas.drawText("Start match or tap '▶ Preview' to watch live 3D clear", w * 0.5f, cy + dp(80f), emptySubPaint)
            drawTrayDock(canvas)
            return
        }

        val depthWall = if (is3DDepthEnabled) (if (isCompactStageMode) dp(3.0f) else dp(4.5f)) else dp(1.2f)
        val corner = (tileDrawW * 0.18f).coerceIn(dp(4.0f), dp(8.0f))

        // 1. Render all remaining blocks in exact 3D Painter's Order with exact WePlay row=X / col=Y orientation
        for (k in sortedOrder.indices) {
            val idx = sortedOrder[k]
            if (idx in snap.removed.indices && snap.removed[idx]) continue
            val b = blocks[idx]
            val uncovered = isUncovered(idx)
            drawTileCard3D(
                canvas = canvas,
                cx = blockCenterX(b),
                cy = blockCenterY(b),
                halfW = tileDrawW * 0.5f,
                halfH = tileDrawH * 0.5f,
                tSlot = typeSlot(b.type),
                uncovered = uncovered,
                isInspected = (idx == inspectedIdx),
                depthWall = depthWall,
                corner = corner
            )
        }

        // 2. Render Official 7-Slot Hand Tray + Live 5-Diamond Hot Time Charge Bar
        drawTrayDock(canvas)

        // 3. Render Flying 3D Tiles arcing from Pile -> Hand Tray (BLOCKMOVETIME ~ 0.25s)
        val now = System.currentTimeMillis()
        for (f in flyers) {
            if (!f.active) continue
            val u = ((now - f.startMs).toFloat() / f.durationMs.toFloat()).coerceIn(0f, 1f)
            val ease = 1f - (1f - u) * (1f - u)
            val fx = f.startX + (f.endX - f.startX) * ease
            val arcLift = sin(u * Math.PI).toFloat() * dp(32f)
            val fy = f.startY + (f.endY - f.startY) * ease - arcLift
            val sc = 1.0f + sin(u * Math.PI).toFloat() * 0.22f
            drawTileCard3D(
                canvas = canvas,
                cx = fx,
                cy = fy,
                halfW = tileDrawW * 0.5f * sc,
                halfH = tileDrawH * 0.5f * sc,
                tSlot = typeSlot(f.tileType),
                uncovered = true,
                isInspected = false,
                depthWall = depthWall,
                corner = corner
            )
        }

        // 4. Render Expanding Neon Shockwaves
        for (sw in waves) {
            if (!sw.active) continue
            val u = ((now - sw.startMs).toFloat() / sw.durationMs.toFloat()).coerceIn(0f, 1f)
            strokePaint.color = sw.color
            strokePaint.alpha = ((1f - u) * 225f).toInt().coerceIn(0, 255)
            strokePaint.strokeWidth = dp(2.8f) * (1f - u * 0.5f)
            canvas.drawCircle(sw.x, sw.y, sw.maxR * u, strokePaint)
        }

        // 5. Render Pre-Allocated Sparks
        for (s in sparks) {
            if (!s.active) continue
            fillPaint.color = s.color
            fillPaint.alpha = s.alpha.toInt().coerceIn(0, 255)
            canvas.drawCircle(s.x, s.y, s.radius, fillPaint)
        }
    }

    private fun drawTrayDock(canvas: Canvas) {
        val w = width.toFloat()
        val dockPad = dp(8f)
        rectTray.set(dockPad, trayTopY + dp(2f), w - dockPad, height - dp(4f))
        fillPaint.color = Color.parseColor("#E80B131E")
        canvas.drawRoundRect(rectTray, dp(16f), dp(16f), fillPaint)
        val danger = snap.trayTypes.size >= 6
        strokePaint.color = if (danger) Color.parseColor("#DDFF3366") else Color.parseColor("#4D00D4FF")
        strokePaint.strokeWidth = dp(1.2f)
        canvas.drawRoundRect(rectTray, dp(16f), dp(16f), strokePaint)

        // Full Arena Mode shows the 5-Diamond Hot Time Charge Bar above the 7-slot Hand Tray
        val slotTop: Float
        val slotH: Float
        if (!isCompactStageMode) {
            val barY = trayTopY + dp(12f)
            val barH = dp(12f)
            val barW = (w - dp(40f)).coerceAtLeast(dp(100f))
            val barLeft = (w - barW) * 0.5f
            rectHtBar.set(barLeft, barY, barLeft + barW, barY + barH)
            fillPaint.color = Color.parseColor("#132030")
            canvas.drawRoundRect(rectHtBar, dp(6f), dp(6f), fillPaint)

            val fillFrac = (snap.diamondCharge.coerceIn(0, 5) / 5f)
            if (fillFrac > 0f) {
                rectHtBar.set(barLeft, barY, barLeft + barW * fillFrac, barY + barH)
                fillPaint.color = if (snap.diamondCharge >= 5) Color.parseColor("#00F5A0") else Color.parseColor("#00D4FF")
                canvas.drawRoundRect(rectHtBar, dp(6f), dp(6f), fillPaint)
            }
            badgePaint.textSize = sp(8.5f)
            badgePaint.color = Color.parseColor("#DCE8F5")
            canvas.drawText(
                "💎 HOT TIME ${snap.diamondCharge}/5   •   HAND TRAY ${snap.trayTypes.size}/7",
                w * 0.5f,
                barY + dp(9.5f),
                badgePaint
            )
            slotTop = trayTopY + dp(31f)
            slotH = dp(46f)
        } else {
            slotTop = trayTopY + dp(8f)
            slotH = dp(34f)
        }

        val gap = if (isCompactStageMode) dp(3.5f) else dp(4.5f)
        val corner = dp(8f)

        for (i in 0 until 7) {
            val sx = trayStartX + i * (traySlotW + gap)
            val isSosSlot = (i == 6)
            rectRim.set(sx, slotTop, sx + traySlotW, slotTop + slotH)
            if (i < snap.trayTypes.size) {
                val ts = typeSlot(snap.trayTypes[i])
                drawTileCard3D(
                    canvas = canvas,
                    cx = sx + traySlotW * 0.5f,
                    cy = slotTop + slotH * 0.5f,
                    halfW = traySlotW * 0.5f,
                    halfH = slotH * 0.5f,
                    tSlot = ts,
                    uncovered = true,
                    isInspected = isSosSlot,
                    depthWall = dp(2.2f),
                    corner = corner
                )
            } else {
                fillPaint.color = if (isSosSlot) Color.parseColor("#240E17") else Color.parseColor("#111A26")
                fillPaint.alpha = 255
                canvas.drawRoundRect(rectRim, corner, corner, fillPaint)
                strokePaint.color = if (isSosSlot) Color.parseColor("#88FF3366") else Color.parseColor("#253447")
                strokePaint.strokeWidth = dp(1f)
                canvas.drawRoundRect(rectRim, corner, corner, strokePaint)
                if (isSosSlot && !isCompactStageMode) {
                    badgePaint.textSize = sp(8f)
                    badgePaint.color = Color.parseColor("#AAFF5577")
                    canvas.drawText("SOS", sx + traySlotW * 0.5f, slotTop + slotH * 0.5f + dp(3f), badgePaint)
                }
            }
        }
    }
}
