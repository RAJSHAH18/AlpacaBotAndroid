package com.alpaca.bot

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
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
 * 1:1 Crazy Alpaca 3D Board Replica (APEX 5.2):
 * - Exact WePlay PileArea orientation: block.row = Horizontal X (16u), block.col = Vertical Y (20u)
 * - Exact portrait 80:90 tile aspect ratio with authentic 3D extruded Mahjong tile depth
 * - Custom vector artwork matching real WePlay visuals (Cotton Wool T2, Green Plant T6, Pea Pod T8, White Ball T11)
 * - Toggleable T# server-ID badges so you can verify exact block types 1:1
 * - Interactive ZERO-PAUSE On-Map 3-Layer Deep Stack Peek Overlay (highlights L-1 Cyan, L-2 Amber, L-3 Violet + Glass Callout!)
 * - ZERO heap allocations inside onDraw(); strictly pauses when hidden/off-tab.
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
            if (isShown && isWindowVis) invalidate()
        }

    var is3DDepthEnabled: Boolean = true
        set(value) {
            field = value
            computeTransform()
            if (isShown && isWindowVis) invalidate()
        }

    var isXRayEnabled: Boolean = false
        set(value) {
            field = value
            if (isShown && isWindowVis) invalidate()
        }

    var isClassicIvoryStyle: Boolean = true
        set(value) {
            field = value
            if (isShown && isWindowVis) invalidate()
        }

    var showTypeIds: Boolean = true
        set(value) {
            field = value
            if (isShown && isWindowVis) invalidate()
        }

    var onTileInspected: ((String) -> Unit)? = null

    // On-Map 3-Layer Stack Peek State (pre-allocated, updated without pausing live board!)
    private var inspectedIdx: Int = -1
    private val depthTagByIdx = IntArray(360)   // 0=none, 1=L-1 direct, 2=L-2 next, 3=L-3 deep
    private val layer1List = IntArray(12)
    private var layer1Count = 0
    private val layer2List = IntArray(12)
    private var layer2Count = 0
    private val layer3List = IntArray(12)
    private var layer3Count = 0
    private var totalBuriedInStack = 0
    private val bfsVisited = BooleanArray(360)
    private val bfsQIdx = IntArray(360)
    private val bfsQDepth = IntArray(360)

    private var isWindowVis: Boolean = true
    private var frameAnim: ValueAnimator? = null
    private var lastTickMs: Long = 0L

    // Exact WePlay PileArea board-to-screen transform (row -> X, col -> Y, tile ratio 80:90)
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

    // Pre-allocated animation & drawing objects (ZERO GC inside onDraw!)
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
    private val rectCallout = RectF()
    private val rectCloseBtn = RectF()
    private val rectMiniPill = RectF()
    private val leafPath = Path()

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
    private val calloutTitlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.LEFT
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val calloutSubPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.LEFT
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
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

    // 100% Exact Official Crazy Alpaca c_2.txt Constant.BlockType (1..16)
    private val typeNames = arrayOf(
        "Unknown",  // 0
        "Diamond",  // 1
        "Cotton",   // 2 (Wool/Cotton)
        "Milk",     // 3
        "Plate",    // 4
        "Maize",    // 5
        "Plant",    // 6 (Tree/Plant)
        "Cheese",   // 7
        "Pea",      // 8
        "Carrot",   // 9
        "Scarf",    // 10
        "Ball",     // 11 (White Ball)
        "Cap",      // 12
        "Fork",     // 13
        "Cake",     // 14
        "Lamb",     // 15
        "Shashlik"  // 16
    )

    // Custom Canvas vectors for T2 (Cotton), T6 (Plant), T8 (Pea), T11 (White Ball); emojis for others
    private val typeGlyphs = arrayOf(
        "?",  // 0
        "💎", // 1 Diamond
        "",   // 2 Cotton/Wool (custom fluffy white cotton cloud vector!)
        "🥛", // 3 Milk
        "🍽️", // 4 Plate
        "🌽", // 5 Maize
        "",   // 6 Plant/Tree (custom green sprout plant vector!)
        "🧀", // 7 Cheese
        "",   // 8 Pea (custom emerald 3-pea pod vector!)
        "🥕", // 9 Carrot
        "🧣", // 10 Scarf
        "",   // 11 White Ball (custom pearlescent white ball vector!)
        "🧢", // 12 Cap
        "🍴", // 13 Fork
        "🍰", // 14 Cake
        "🐑", // 15 Lamb
        "🍢"  // 16 Shashlik
    )

    private val neonFace = intArrayOf(
        Color.parseColor("#1D2A3A"),
        Color.parseColor("#0A3654"),
        Color.parseColor("#2A3346"),
        Color.parseColor("#18334A"),
        Color.parseColor("#243347"),
        Color.parseColor("#3E3211"),
        Color.parseColor("#113A28"),
        Color.parseColor("#443010"),
        Color.parseColor("#163D22"),
        Color.parseColor("#452310"),
        Color.parseColor("#451822"),
        Color.parseColor("#1E2C42"),
        Color.parseColor("#142C4C"),
        Color.parseColor("#2A2F3D"),
        Color.parseColor("#461C34"),
        Color.parseColor("#2D2A3F"),
        Color.parseColor("#421D16")
    )
    private val neonSide = intArrayOf(
        Color.parseColor("#0D1520"),
        Color.parseColor("#041C2E"),
        Color.parseColor("#161D2A"),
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
        Color.parseColor("#00E5FF"),
        Color.parseColor("#E2E8F0"),
        Color.parseColor("#38BDF8"),
        Color.parseColor("#94A3B8"),
        Color.parseColor("#FACC15"),
        Color.parseColor("#34D399"),
        Color.parseColor("#FBBF24"),
        Color.parseColor("#4ADE80"),
        Color.parseColor("#FB923C"),
        Color.parseColor("#FB7185"),
        Color.parseColor("#F1F5F9"),
        Color.parseColor("#60A5FA"),
        Color.parseColor("#CBD5E1"),
        Color.parseColor("#F9A8D4"),
        Color.parseColor("#C4B5FD"),
        Color.parseColor("#F87171")
    )

    private fun typeSlot(t: Int): Int = if (t in 1..16) t else (1 + ((t - 1).coerceAtLeast(0) % 16))

    fun renderSnapshot(newSnap: LiveBoardSnapshot) {
        val boardChanged = (newSnap.blocks !== snap.blocks) || (newSnap.totalCount != snap.totalCount)
        snap = newSnap
        if (boardChanged) {
            clearInspection()
            lastProcessedFxSeq = 0L
            for (f in flyers) f.active = false
            for (s in sparks) s.active = false
            for (w in waves) w.active = false
            val n = newSnap.blocks.size
            sortedOrder = IntArray(n) { it }
            val sorted = sortedOrder.sortedWith(
                compareBy<Int>({ newSnap.blocks[it].layer }, { newSnap.blocks[it].col }, { newSnap.blocks[it].row })
            )
            for (i in sorted.indices) sortedOrder[i] = sorted[i]
            computeTransform()
        } else if (inspectedIdx >= 0) {
            // Live non-pausing refresh of the 3-layer stack while tiles clear underneath!
            if (inspectedIdx in snap.removed.indices && snap.removed[inspectedIdx]) {
                // Auto-promote peek to the first still-alive direct underneath tile, or dismiss cleanly
                var promoted = -1
                for (i in 0 until layer1Count) {
                    val cIdx = layer1List[i]
                    if (cIdx in snap.removed.indices && !snap.removed[cIdx]) {
                        promoted = cIdx
                        break
                    }
                }
                if (promoted >= 0) {
                    computeStackPeek(promoted)
                } else {
                    clearInspection()
                }
            } else {
                computeStackPeek(inspectedIdx)
            }
        }

        if (newSnap.version != lastLoadedVersion) {
            lastLoadedVersion = newSnap.version
            if (isShown && isWindowVis) {
                for (ev in newSnap.recentFx) {
                    if (ev.seq <= lastProcessedFxSeq) continue
                    lastProcessedFxSeq = ev.seq
                    when (ev.kind) {
                        1 -> spawnFlyer(ev.blockIdx, ev.tileType, ev.targetSlot)
                        2 -> spawnTripletBurst(ev.targetSlot, ev.tileType)
                        3 -> spawnHotTimeBlast()
                    }
                }
            } else {
                // Advance FX cursor silently off-tab so switching into Arena never replays stale explosions!
                newSnap.recentFx.lastOrNull()?.let { lastProcessedFxSeq = it.seq }
            }
        }

        syncAnimLoop()
        if (isShown && isWindowVis && visibility == VISIBLE) invalidate()
    }

    fun clearInspection() {
        inspectedIdx = -1
        layer1Count = 0
        layer2Count = 0
        layer3Count = 0
        totalBuriedInStack = 0
        depthTagByIdx.fill(0)
        rectCloseBtn.setEmpty()
    }

    /**
     * Instant zero-allocation 3-Layer downward BFS from the tapped tile through `coveredBy`.
     * Runs live without pausing the board or solver!
     */
    private fun computeStackPeek(rootIdx: Int) {
        val n = snap.blocks.size
        if (rootIdx !in 0 until n || rootIdx >= depthTagByIdx.size) {
            clearInspection()
            return
        }
        inspectedIdx = rootIdx
        depthTagByIdx.fill(0)
        bfsVisited.fill(false)
        layer1Count = 0
        layer2Count = 0
        layer3Count = 0
        totalBuriedInStack = 0

        var head = 0
        var tail = 0
        bfsVisited[rootIdx] = true
        bfsQIdx[tail] = rootIdx
        bfsQDepth[tail] = 0
        tail++

        while (head < tail) {
            val cur = bfsQIdx[head]
            val dep = bfsQDepth[head]
            head++
            val children = snap.coveredBy.getOrNull(cur) ?: continue
            for (ch in children) {
                if (ch !in 0 until n || ch >= bfsVisited.size) continue
                if (ch in snap.removed.indices && snap.removed[ch]) continue
                if (bfsVisited[ch]) continue
                bfsVisited[ch] = true
                val nextDep = dep + 1
                totalBuriedInStack++
                if (nextDep <= 3) {
                    depthTagByIdx[ch] = nextDep
                    when (nextDep) {
                        1 -> if (layer1Count < layer1List.size) layer1List[layer1Count++] = ch
                        2 -> if (layer2Count < layer2List.size) layer2List[layer2Count++] = ch
                        3 -> if (layer3Count < layer3List.size) layer3List[layer3Count++] = ch
                    }
                }
                if (tail < bfsQIdx.size) {
                    bfsQIdx[tail] = ch
                    bfsQDepth[tail] = nextDep
                    tail++
                }
            }
        }
    }

    private fun countLiveCovers(idx: Int): Int {
        val cov = snap.covers.getOrNull(idx) ?: return 0
        var cnt = 0
        for (c in cov) {
            if (c in snap.removed.indices && !snap.removed[c]) cnt++
        }
        return cnt
    }

    private fun computeTransform() {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val trayAreaH = if (isCompactStageMode) dp(52f) else dp(88f)
        trayTopY = h - trayAreaH
        val slotGap = if (isCompactStageMode) dp(3.5f) else dp(4.5f)
        traySlotW = ((w - dp(24f) - slotGap * 6f) / 7f).coerceIn(dp(26f), dp(46f))
        val totalTrayW = traySlotW * 7f + slotGap * 6f
        trayStartX = (w - totalTrayW) * 0.5f

        val blocks = snap.blocks
        if (blocks.isEmpty()) return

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
        val twRow = snap.tileWRow.toFloat().coerceAtLeast(8f)
        val thCol = snap.tileHCol.toFloat().coerceAtLeast(8f)
        minRowX = minR
        minColY = minC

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
        val shouldRun = isShown && isWindowVis && visibility == VISIBLE && hasActiveFx()
        if (shouldRun) {
            if (frameAnim?.isRunning == true) return
            lastTickMs = System.currentTimeMillis()
            frameAnim = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 1000L
                repeatCount = ValueAnimator.INFINITE
                interpolator = LinearInterpolator()
                addUpdateListener {
                    if (!isShown || !isWindowVis) {
                        stopAnimLoop()
                        return@addUpdateListener
                    }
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

    fun onVisibilityStateChanged() {
        syncAnimLoop()
        if (isShown && isWindowVis && visibility == VISIBLE) {
            computeTransform()
            invalidate()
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
        if (visibility != VISIBLE || !isShown) stopAnimLoop() else syncAnimLoop()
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
        when (tSlot) {
            2 -> {
                // Type 2 (Wool / White Cotton Cloud — exact WePlay fluffy cotton visual!)
                val r = sizePx * 0.165f
                fillPaint.color = Color.parseColor("#CBD5E1")
                fillPaint.alpha = alpha
                canvas.drawCircle(cx, cy + r * 0.35f, r * 1.25f, fillPaint)
                fillPaint.color = Color.WHITE
                fillPaint.alpha = alpha
                canvas.drawCircle(cx - r * 0.85f, cy + r * 0.12f, r * 0.92f, fillPaint)
                canvas.drawCircle(cx + r * 0.85f, cy + r * 0.12f, r * 0.92f, fillPaint)
                canvas.drawCircle(cx - r * 0.38f, cy - r * 0.45f, r * 0.95f, fillPaint)
                canvas.drawCircle(cx + r * 0.42f, cy - r * 0.42f, r * 0.92f, fillPaint)
                canvas.drawCircle(cx, cy + r * 0.08f, r * 1.05f, fillPaint)
                strokePaint.color = Color.parseColor("#94A3B8")
                strokePaint.alpha = (alpha * 0.85f).toInt()
                strokePaint.strokeWidth = dp(0.95f)
                canvas.drawCircle(cx, cy, r * 1.48f, strokePaint)
                return
            }
            6 -> {
                // Type 6 (Tree / Green Sprout Plant — matches WePlay vibrant green plant tile!)
                val s = sizePx * 0.34f
                strokePaint.color = Color.parseColor("#15803D")
                strokePaint.alpha = alpha
                strokePaint.strokeWidth = dp(2.0f)
                canvas.drawLine(cx, cy + s * 0.85f, cx, cy - s * 0.15f, strokePaint)
                // Left leaf
                leafPath.reset()
                leafPath.moveTo(cx, cy + s * 0.15f)
                leafPath.quadTo(cx - s * 0.95f, cy - s * 0.10f, cx - s * 0.72f, cy - s * 0.72f)
                leafPath.quadTo(cx - s * 0.08f, cy - s * 0.55f, cx, cy + s * 0.15f)
                fillPaint.color = Color.parseColor("#22C55E")
                fillPaint.alpha = alpha
                canvas.drawPath(leafPath, fillPaint)
                // Right leaf
                leafPath.reset()
                leafPath.moveTo(cx, cy + s * 0.05f)
                leafPath.quadTo(cx + s * 0.95f, cy - s * 0.22f, cx + s * 0.75f, cy - s * 0.82f)
                leafPath.quadTo(cx + s * 0.08f, cy - s * 0.62f, cx, cy + s * 0.05f)
                fillPaint.color = Color.parseColor("#4ADE80")
                fillPaint.alpha = alpha
                canvas.drawPath(leafPath, fillPaint)
                return
            }
            8 -> {
                // Type 8 (Pea — crisp emerald green pea pod with 3 glowing peas!)
                val rx = sizePx * 0.34f
                val ry = sizePx * 0.19f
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
            11 -> {
                // Type 11 (White Ball — pearlescent glossy white ball matching WePlay!)
                val r = sizePx * 0.27f
                fillPaint.color = Color.parseColor("#E2E8F0")
                fillPaint.alpha = alpha
                canvas.drawCircle(cx, cy, r, fillPaint)
                fillPaint.color = Color.WHITE
                fillPaint.alpha = alpha
                canvas.drawCircle(cx - r * 0.16f, cy - r * 0.16f, r * 0.74f, fillPaint)
                strokePaint.color = Color.parseColor("#64748B")
                strokePaint.alpha = (alpha * 0.9f).toInt()
                strokePaint.strokeWidth = dp(1.1f)
                canvas.drawCircle(cx, cy, r, strokePaint)
                // Soft curved highlight seam
                strokePaint.color = Color.parseColor("#94A3B8")
                strokePaint.strokeWidth = dp(0.9f)
                rectPea.set(cx - r * 0.65f, cy - r * 0.45f, cx + r * 0.65f, cy + r * 0.55f)
                canvas.drawArc(rectPea, 18f, 140f, false, strokePaint)
                return
            }
        }
        glyphPaint.textSize = (sizePx * 0.50f).coerceIn(sp(9.5f), sp(22f))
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
        stackDepth: Int,
        depthWall: Float,
        corner: Float,
        drawIdBadge: Boolean
    ) {
        val isDiamond = (tSlot == 1)
        val isHighlighted = isInspected || stackDepth > 0

        // 1. Cast Layer Shadow
        if (is3DDepthEnabled) {
            rectShadow.set(cx - halfW + dp(1.8f), cy - halfH + depthWall + dp(1.8f), cx + halfW + dp(2.8f), cy + halfH + depthWall + dp(3.0f))
            fillPaint.color = if (uncovered || isHighlighted) Color.parseColor("#70000000") else Color.parseColor("#3E000000")
            canvas.drawRoundRect(rectShadow, corner, corner, fillPaint)
        }

        // 2. 3D Extruded Side Base Wall
        rectSide.set(cx - halfW, cy - halfH + depthWall, cx + halfW, cy + halfH + depthWall)
        if (isClassicIvoryStyle) {
            fillPaint.color = if (isDiamond) Color.parseColor("#0B5EA8") else Color.parseColor("#428A5B")
        } else {
            fillPaint.color = neonSide[tSlot]
        }
        fillPaint.alpha = if (uncovered || isHighlighted) 255 else if (isXRayEnabled) 155 else 210
        canvas.drawRoundRect(rectSide, corner, corner, fillPaint)

        // 3. Main Top Face
        rectMain.set(cx - halfW, cy - halfH, cx + halfW, cy + halfH)
        if (isClassicIvoryStyle) {
            fillPaint.color = if (isDiamond) Color.parseColor("#133D70") else Color.parseColor("#F5F9EE")
        } else {
            fillPaint.color = neonFace[tSlot]
        }
        fillPaint.alpha = if (uncovered || isHighlighted) 255 else if (isXRayEnabled) 170 else 225
        canvas.drawRoundRect(rectMain, corner, corner, fillPaint)

        // 4. Crisp 3D Bevel Rim Border (color-coded by 3-layer stack peek depth!)
        strokePaint.strokeWidth = when {
            isInspected -> dp(2.5f)
            stackDepth > 0 -> dp(2.0f)
            isDiamond -> dp(1.5f)
            else -> dp(1.05f)
        }
        strokePaint.color = when {
            isInspected -> Color.parseColor("#00F5A0")
            stackDepth == 1 -> Color.parseColor("#00D4FF")
            stackDepth == 2 -> Color.parseColor("#FFB800")
            stackDepth == 3 -> Color.parseColor("#A78BFA")
            isDiamond -> Color.parseColor("#00E5FF")
            isClassicIvoryStyle -> Color.parseColor("#86C99B")
            else -> accentRims[tSlot]
        }
        strokePaint.alpha = if (isHighlighted) 255 else if (uncovered) 240 else if (isXRayEnabled) 140 else 100
        canvas.drawRoundRect(rectMain, corner, corner, strokePaint)

        // 5. Official Tile Icon
        val showGlyph = uncovered || isXRayEnabled || isHighlighted || snap.blocks.size <= 70
        if (showGlyph) {
            val gAlpha = if (uncovered || isHighlighted) 255 else if (isXRayEnabled) 195 else 115
            drawTileSymbol(canvas, tSlot, cx, cy, halfH * 2f, gAlpha)
        }

        // 6. Authentic WePlay Dark Mask on Buried Tiles (lifted for X-Ray or active Stack Peek)
        if (!uncovered && !isXRayEnabled && !isHighlighted) {
            fillPaint.color = if (isClassicIvoryStyle) Color.parseColor("#8C081018") else Color.parseColor("#7805070B")
            canvas.drawRoundRect(rectMain, corner, corner, fillPaint)
        }

        // 7. Tiny Server Type ID badge (e.g. "2", "6", "11") or Stack Depth Tag ("-1", "-2", "-3")
        if (stackDepth in 1..3 && halfW >= dp(9f)) {
            val tagCol = when (stackDepth) {
                1 -> Color.parseColor("#00D4FF")
                2 -> Color.parseColor("#FFB800")
                else -> Color.parseColor("#A78BFA")
            }
            val bw = dp(13f)
            val bh = dp(10.5f)
            rectMiniPill.set(cx + halfW - bw - dp(1.5f), cy - halfH + dp(1.5f), cx + halfW - dp(1.5f), cy - halfH + dp(1.5f) + bh)
            fillPaint.color = tagCol
            fillPaint.alpha = 245
            canvas.drawRoundRect(rectMiniPill, dp(3f), dp(3f), fillPaint)
            badgePaint.textSize = sp(7.2f)
            badgePaint.color = Color.parseColor("#04100C")
            canvas.drawText("-$stackDepth", rectMiniPill.centerX(), rectMiniPill.bottom - dp(2.2f), badgePaint)
        } else if (drawIdBadge && showTypeIds && uncovered && !isCompactStageMode && halfW >= dp(12f)) {
            badgePaint.textSize = sp(6.8f)
            badgePaint.color = if (isDiamond || !isClassicIvoryStyle) Color.parseColor("#AAFFFFFF") else Color.parseColor("#8A1E3A2F")
            canvas.drawText("$tSlot", cx - halfW + dp(5.5f), cy - halfH + dp(8.5f), badgePaint)
        }
    }

    /**
     * Draws the Floating 3D Glass 3-Layer Stack Peek Callout right on the Map Canvas (ZERO pause!).
     */
    private fun drawStackPeekCallout(canvas: Canvas) {
        if (isCompactStageMode || inspectedIdx !in snap.blocks.indices) return
        if (inspectedIdx in snap.removed.indices && snap.removed[inspectedIdx]) return

        val root = snap.blocks[inspectedIdx]
        val w = width.toFloat()
        val cardW = (w - dp(20f)).coerceAtMost(dp(336f))
        val hasL1 = layer1Count > 0
        val hasL2 = layer2Count > 0
        val hasL3 = layer3Count > 0
        val rowCount = (if (hasL1) 1 else 0) + (if (hasL2) 1 else 0) + (if (hasL3) 1 else 0)
        val cardH = dp(48f) + (rowCount.coerceAtLeast(1) * dp(28f)) + dp(18f)

        val tileY = blockCenterY(root)
        val cx = (w - cardW) * 0.5f
        // Smartly anchor ABOVE the tapped tile if it's in the lower half, or BELOW if in the upper half
        val topY = if (tileY > trayTopY * 0.52f) {
            (dp(10f)).coerceAtMost((tileY - tileDrawH * 0.65f - cardH).coerceAtLeast(dp(8f)))
        } else {
            (tileY + tileDrawH * 0.65f + dp(8f)).coerceAtMost((trayTopY - cardH - dp(8f)).coerceAtLeast(dp(8f)))
        }

        rectCallout.set(cx, topY, cx + cardW, topY + cardH)

        // Subtle connector laser line from tapped tile to callout card
        strokePaint.color = Color.parseColor("#AA00F5A0")
        strokePaint.strokeWidth = dp(1.4f)
        val anchorY = if (rectCallout.centerY() < tileY) rectCallout.bottom else rectCallout.top
        canvas.drawLine(blockCenterX(root), tileY, rectCallout.centerX(), anchorY, strokePaint)

        // Glass Card Backdrop + Glowing Mint-Cyan Border
        fillPaint.color = Color.parseColor("#F209131F")
        fillPaint.alpha = 246
        canvas.drawRoundRect(rectCallout, dp(16f), dp(16f), fillPaint)
        strokePaint.color = Color.parseColor("#CC00F5A0")
        strokePaint.strokeWidth = dp(1.4f)
        canvas.drawRoundRect(rectCallout, dp(16f), dp(16f), strokePaint)

        // Top Header: Tapped Tile Icon + Official Name + Type ID + Layer + State + Close X
        val rootSlot = typeSlot(root.type)
        val iconCx = rectCallout.left + dp(20f)
        val iconCy = rectCallout.top + dp(21f)
        drawTileSymbol(canvas, rootSlot, iconCx, iconCy, dp(24f), 255)

        val stateTxt = if (isUncovered(inspectedIdx)) "OPEN" else "COVERED"
        calloutTitlePaint.textSize = sp(11.8f)
        calloutTitlePaint.color = Color.parseColor("#F5F9FF")
        canvas.drawText(
            "${typeNames[rootSlot]} (T${root.type}) • L${root.layer} • $stateTxt",
            rectCallout.left + dp(36f),
            rectCallout.top + dp(20f),
            calloutTitlePaint
        )
        calloutSubPaint.textSize = sp(9.2f)
        calloutSubPaint.color = Color.parseColor("#00F5A0")
        canvas.drawText(
            "3-LAYER X-RAY STACK  •  ${totalBuriedInStack} BURIED BELOW",
            rectCallout.left + dp(36f),
            rectCallout.top + dp(33f),
            calloutSubPaint
        )

        // Dismiss [✕] Button
        val closeR = dp(11f)
        val closeCx = rectCallout.right - dp(19f)
        val closeCy = rectCallout.top + dp(20f)
        rectCloseBtn.set(closeCx - dp(18f), closeCy - dp(18f), closeCx + dp(18f), closeCy + dp(18f))
        fillPaint.color = Color.parseColor("#24FFFFFF")
        canvas.drawCircle(closeCx, closeCy, closeR, fillPaint)
        badgePaint.textSize = sp(10.5f)
        badgePaint.color = Color.parseColor("#E2E8F0")
        canvas.drawText("✕", closeCx, closeCy + dp(3.8f), badgePaint)

        // Horizontal divider
        strokePaint.color = Color.parseColor("#26FFFFFF")
        strokePaint.strokeWidth = dp(0.9f)
        canvas.drawLine(rectCallout.left + dp(12f), rectCallout.top + dp(41f), rectCallout.right - dp(12f), rectCallout.top + dp(41f), strokePaint)

        var rowY = rectCallout.top + dp(47f)
        if (rowCount == 0) {
            calloutSubPaint.textSize = sp(10.5f)
            calloutSubPaint.color = Color.parseColor("#94A3B8")
            canvas.drawText("Base Layer Tile — nothing buried underneath.", rectCallout.left + dp(14f), rowY + dp(16f), calloutSubPaint)
        } else {
            if (hasL1) {
                drawPeekLayerRow(canvas, rectCallout.left + dp(10f), rowY, cardW - dp(20f), "L-1", Color.parseColor("#00D4FF"), layer1List, layer1Count, showFrees = true)
                rowY += dp(28f)
            }
            if (hasL2) {
                drawPeekLayerRow(canvas, rectCallout.left + dp(10f), rowY, cardW - dp(20f), "L-2", Color.parseColor("#FFB800"), layer2List, layer2Count, showFrees = false)
                rowY += dp(28f)
            }
            if (hasL3) {
                drawPeekLayerRow(canvas, rectCallout.left + dp(10f), rowY, cardW - dp(20f), "L-3", Color.parseColor("#A78BFA"), layer3List, layer3Count, showFrees = false)
            }
        }

        // Bottom Live Footer
        calloutSubPaint.textSize = sp(8.5f)
        calloutSubPaint.color = Color.parseColor("#8CA0B8")
        canvas.drawText(
            "Board stays LIVE (zero pause) • Tap tile or ✕ to close",
            rectCallout.left + dp(14f),
            rectCallout.bottom - dp(7f),
            calloutSubPaint
        )
    }

    private fun drawPeekLayerRow(
        canvas: Canvas,
        left: Float,
        top: Float,
        availW: Float,
        tag: String,
        accent: Int,
        idxArr: IntArray,
        cnt: Int,
        showFrees: Boolean
    ) {
        val rowH = dp(23f)
        val tagW = dp(31f)
        rectMiniPill.set(left, top, left + tagW, top + rowH)
        fillPaint.color = (accent and 0x00FFFFFF) or (0x2E shl 24)
        canvas.drawRoundRect(rectMiniPill, dp(7f), dp(7f), fillPaint)
        strokePaint.color = accent
        strokePaint.strokeWidth = dp(1.0f)
        canvas.drawRoundRect(rectMiniPill, dp(7f), dp(7f), strokePaint)
        badgePaint.textSize = sp(8.8f)
        badgePaint.color = accent
        canvas.drawText(tag, rectMiniPill.centerX(), top + dp(14.8f), badgePaint)

        var xCur = left + tagW + dp(6f)
        val rightLim = left + availW - dp(2f)
        val showMax = min(cnt, 4)

        for (i in 0 until showMax) {
            val bIdx = idxArr[i]
            if (bIdx !in snap.blocks.indices) continue
            val b = snap.blocks[bIdx]
            val ts = typeSlot(b.type)
            val freesNow = showFrees && countLiveCovers(bIdx) <= 1
            val label = if (freesNow) "T${b.type}·L${b.layer}✓" else "T${b.type}·L${b.layer}"
            calloutSubPaint.textSize = sp(8.6f)
            val txtW = calloutSubPaint.measureText(label)
            val chipW = dp(22f) + txtW + dp(8f)
            if (xCur + chipW > rightLim) break

            rectMiniPill.set(xCur, top, xCur + chipW, top + rowH)
            fillPaint.color = if (freesNow) Color.parseColor("#2400F5A0") else Color.parseColor("#18FFFFFF")
            canvas.drawRoundRect(rectMiniPill, dp(7f), dp(7f), fillPaint)
            strokePaint.color = if (freesNow) Color.parseColor("#AA00F5A0") else Color.parseColor("#35FFFFFF")
            strokePaint.strokeWidth = dp(0.9f)
            canvas.drawRoundRect(rectMiniPill, dp(7f), dp(7f), strokePaint)

            drawTileSymbol(canvas, ts, xCur + dp(11.5f), top + rowH * 0.5f, dp(16.5f), 255)
            calloutSubPaint.color = if (freesNow) Color.parseColor("#00F5A0") else Color.parseColor("#E2E8F0")
            canvas.drawText(label, xCur + dp(21f), top + dp(14.6f), calloutSubPaint)
            xCur += chipW + dp(5f)
        }

        if (cnt > showMax && xCur + dp(24f) <= rightLim) {
            calloutSubPaint.textSize = sp(8.6f)
            calloutSubPaint.color = accent
            canvas.drawText("+${cnt - showMax}", xCur + dp(2f), top + dp(14.6f), calloutSubPaint)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.action == MotionEvent.ACTION_UP && snap.blocks.isNotEmpty()) {
            val tx = event.x
            val ty = event.y

            // 1. Tap on Close [✕] button inside Callout Card
            if (inspectedIdx >= 0 && !rectCloseBtn.isEmpty && rectCloseBtn.contains(tx, ty)) {
                clearInspection()
                onTileInspected?.invoke("1:1 Official Pattern • Tap upper face of any tile for 3-Layer Stack Peek")
                invalidate()
                return true
            }

            // 2. Hit-test topmost tile under finger (upper face!)
            for (k in sortedOrder.lastIndex downTo 0) {
                val idx = sortedOrder[k]
                if (idx in snap.removed.indices && snap.removed[idx]) continue
                val b = snap.blocks[idx]
                val cx = blockCenterX(b)
                val cy = blockCenterY(b)
                if (tx >= cx - tileDrawW * 0.5f && tx <= cx + tileDrawW * 0.5f &&
                    ty >= cy - tileDrawH * 0.5f && ty <= cy + tileDrawH * 0.5f
                ) {
                    if (idx == inspectedIdx) {
                        clearInspection()
                        onTileInspected?.invoke("1:1 Official Pattern • Tap upper face of any tile for 3-Layer Stack Peek")
                    } else {
                        computeStackPeek(idx)
                        val ts = typeSlot(b.type)
                        val stateTxt = if (isUncovered(idx)) "OPEN" else "COVERED"
                        val info = "L${b.layer} • ${typeNames[ts]} (T${b.type}) • $stateTxt • L-1:$layer1Count  L-2:$layer2Count  L-3:$layer3Count"
                        onTileInspected?.invoke(info)
                    }
                    invalidate()
                    return true
                }
            }

            // 3. Tap on empty background dismisses active callout cleanly
            if (inspectedIdx >= 0) {
                clearInspection()
                onTileInspected?.invoke("1:1 Official Pattern • Tap upper face of any tile for 3-Layer Stack Peek")
                invalidate()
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
            canvas.drawText("Start match or tap '▶ Preview' to test 3-Layer Stack Peek", w * 0.5f, cy + dp(80f), emptySubPaint)
            drawTrayDock(canvas)
            return
        }

        val depthWall = if (is3DDepthEnabled) (if (isCompactStageMode) dp(3.0f) else dp(4.5f)) else dp(1.2f)
        val corner = (tileDrawW * 0.18f).coerceIn(dp(4.0f), dp(8.0f))

        // 1. Render all remaining blocks in exact 3D Painter's Order
        for (k in sortedOrder.indices) {
            val idx = sortedOrder[k]
            if (idx in snap.removed.indices && snap.removed[idx]) continue
            val b = blocks[idx]
            val uncovered = isUncovered(idx)
            val sDepth = if (idx < depthTagByIdx.size) depthTagByIdx[idx] else 0
            drawTileCard3D(
                canvas = canvas,
                cx = blockCenterX(b),
                cy = blockCenterY(b),
                halfW = tileDrawW * 0.5f,
                halfH = tileDrawH * 0.5f,
                tSlot = typeSlot(b.type),
                uncovered = uncovered,
                isInspected = (idx == inspectedIdx),
                stackDepth = sDepth,
                depthWall = depthWall,
                corner = corner,
                drawIdBadge = true
            )
        }

        // 2. Render Official 7-Slot Hand Tray + Live 5-Diamond Hot Time Charge Bar
        drawTrayDock(canvas)

        // 3. Render Flying 3D Tiles arcing from Pile -> Hand Tray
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
                stackDepth = 0,
                depthWall = depthWall,
                corner = corner,
                drawIdBadge = false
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

        // 6. Floating On-Map 3-Layer Stack Peek Glass Callout (topmost, zero pause!)
        drawStackPeekCallout(canvas)
    }

    private fun drawTrayDock(canvas: Canvas) {
        val w = width.toFloat()
        val dockPad = dp(8f)
        rectTray.set(dockPad, trayTopY + dp(2f), w - dockPad, height - dp(4f))
        fillPaint.color = Color.parseColor("#E80B131E")
        fillPaint.alpha = 255
        canvas.drawRoundRect(rectTray, dp(16f), dp(16f), fillPaint)
        val danger = snap.trayTypes.size >= 6
        strokePaint.color = if (danger) Color.parseColor("#DDFF3366") else Color.parseColor("#4D00D4FF")
        strokePaint.strokeWidth = dp(1.2f)
        canvas.drawRoundRect(rectTray, dp(16f), dp(16f), strokePaint)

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
                    stackDepth = 0,
                    depthWall = dp(2.2f),
                    corner = corner,
                    drawIdBadge = true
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
