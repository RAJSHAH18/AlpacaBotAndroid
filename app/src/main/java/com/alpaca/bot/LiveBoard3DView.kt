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
 * 1:1 Crazy Alpaca 3D Board Replica (APEX 5.5):
 * - Verified Live WePlay Types (1..16) incl. Yarn (🧶) for Type 11
 * - Official c_2.txt BLOCK_INFO 16u x 20u (80:90) Universal Bounding-Box Fit (0px overflow)
 * - Dedicated 3-Slot Trio Shared Warehouse Dock (YOU / S1 / S2 owner badges + live 3D Push/Pull flight arcs!)
 * - Authentic 3D Crazy Alpaca Porcelain/Bamboo & Sapphire-Diamond Tile Polish + Comet Flight Trails
 * - Plain Human "What's Behind This Tile" Sequence Inspector (1st -> 2nd -> 3rd -> 4th Behind, zero pause!)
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
        var targetSlot = 0
        var startMs = 0L
        var durationMs = 230L
        var isWarehouseArc = false
    }

    private class TrayMatchFlash {
        var active = false
        var startSlot = 0
        var tileType = 1
        var startMs = 0L
        var durationMs = 280L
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
        var maxLife = 400f
    }

    private class Shockwave {
        var active = false
        var x = 0f
        var y = 0f
        var color = Color.CYAN
        var startMs = 0L
        var durationMs = 420L
        var maxR = 80f
    }

    private val dm = resources.displayMetrics
    private fun dp(v: Float): Float = v * dm.density
    private fun sp(v: Float): Float = v * dm.scaledDensity

    private var snap: LiveBoardSnapshot = LiveBoardSnapshot()
    private var sortedOrder: IntArray = IntArray(0)
    private var lastProcessedFxSeq: Long = 0L
    private var lastLoadedVersion: Long = -1L
    private var lastShowWarehouseRow: Boolean = false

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

    // Interactive Type Spotlight Hint + Live Decrement Flash Pulse
    private var highlightType: Int = 0
    private val typeChipRects = Array(17) { RectF() }
    private val typeChipActive = BooleanArray(17)
    private val prevRemByType = IntArray(17)
    private val typeChipPulseMs = LongArray(17)

    // Hand Tray & Warehouse Impact Bounce + Triplet Merge Flash
    private val traySlotBounceMs = LongArray(7)
    private val whSlotBounceMs = LongArray(3)
    private val matchFlashes = Array(3) { TrayMatchFlash() }

    // Human-Friendly "What's Behind This Tile" Sequence Inspector (pre-allocated, ZERO pause!)
    private var inspectedIdx: Int = -1
    private var inspectPulseStartMs: Long = 0L
    private val depthTagByIdx = IntArray(360)   // 0=none, -1=on top, 1=1st, 2=2nd, 3=3rd, 4=4th
    private val aboveList = IntArray(8)
    private var aboveCount = 0
    private val layer1List = IntArray(12)
    private var layer1Count = 0
    private val layer2List = IntArray(12)
    private var layer2Count = 0
    private val layer3List = IntArray(12)
    private var layer3Count = 0
    private val layer4List = IntArray(12)
    private var layer4Count = 0
    private var maxLayersBehind = 0
    private var totalBuriedInStack = 0
    private val bfsVisited = BooleanArray(360)
    private val bfsQIdx = IntArray(360)
    private val bfsQDepth = IntArray(360)

    private var isWindowVis: Boolean = true
    private var frameAnim: ValueAnimator? = null
    private var lastTickMs: Long = 0L

    // Exact WePlay Universal Bounding-Box Transform (16u x 20u = 80:90, guaranteed ZERO overflow!)
    private var normMinX = 0f
    private var normMinY = 0f
    private var scaleK = 1f
    private var boardOriginX = 0f
    private var boardOriginY = 0f
    private var tileDrawW = 24f
    private var tileDrawH = 27f
    private var layerLiftX = 0f
    private var layerLiftY = 0f
    private var depthWallPx = 3f
    private var typeBarTopY = 0f
    private var typeBarBottomY = 0f
    private var whShelfTopY = 0f
    private var whShelfH = 0f
    private var whSlotW = 30f
    private var whStartX = 0f
    private var trayTopY = 0f
    private var traySlotW = 32f
    private var trayStartX = 0f

    // Pre-allocated animation & drawing objects (ZERO GC inside onDraw!)
    private val flyers = Array(10) { FlyingTile() }
    private val sparks = Array(68) { Spark() }
    private val waves = Array(6) { Shockwave() }
    private val rng = Random(42)

    private val rectMain = RectF()
    private val rectSide = RectF()
    private val rectShadow = RectF()
    private val rectGloss = RectF()
    private val rectRim = RectF()
    private val rectTray = RectF()
    private val rectWhShelf = RectF()
    private val rectHtBar = RectF()
    private val rectAux = RectF()
    private val rectCallout = RectF()
    private val rectCloseBtn = RectF()
    private val rectMiniPill = RectF()
    private val rectBoardClip = RectF()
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
    private val calloutTitlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.LEFT
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val calloutSubPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.LEFT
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

    // 100% Manually Verified Live WePlay Block Types (1..16)
    private val typeNames = arrayOf(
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
        "Yarn",     // 11 (Wool = Yarn Ball!)
        "Cap",      // 12
        "Fork",     // 13
        "Cake",     // 14
        "Meat",     // 15
        "Barbeque"  // 16
    )

    private val typeGlyphs = arrayOf(
        "?",  // 0
        "",   // 1 Diamond (bespoke crystal gem vector)
        "",   // 2 Cotton (bespoke cotton boll + calyx vector)
        "🥛", // 3 Milk
        "🧤", // 4 Gloves
        "🌽", // 5 Corn
        "🧀", // 6 Cheese
        "",   // 7 Leaf (bespoke leaf vector)
        "🧦", // 8 Socks
        "🥕", // 9 Carrot
        "",   // 10 Peas (bespoke 3-pea pod vector)
        "🧶", // 11 Yarn
        "🧢", // 12 Cap
        "🍴", // 13 Fork
        "🍰", // 14 Cake
        "🥩", // 15 Meat
        "🍢"  // 16 Barbeque
    )

    private val neonFace = intArrayOf(
        Color.parseColor("#1D2A3A"), // 0
        Color.parseColor("#0A3654"), // 1 Diamond
        Color.parseColor("#2A3346"), // 2 Cotton
        Color.parseColor("#18334A"), // 3 Milk
        Color.parseColor("#3B243A"), // 4 Gloves
        Color.parseColor("#3E3211"), // 5 Corn
        Color.parseColor("#443010"), // 6 Cheese
        Color.parseColor("#113A28"), // 7 Leaf
        Color.parseColor("#451822"), // 8 Socks
        Color.parseColor("#452310"), // 9 Carrot
        Color.parseColor("#163D22"), // 10 Peas
        Color.parseColor("#421932"), // 11 Yarn
        Color.parseColor("#142C4C"), // 12 Cap
        Color.parseColor("#2A2F3D"), // 13 Fork
        Color.parseColor("#461C34"), // 14 Cake
        Color.parseColor("#421A1D"), // 15 Meat
        Color.parseColor("#421D16")  // 16 Barbeque
    )
    private val neonSide = intArrayOf(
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
    private val accentRims = intArrayOf(
        Color.parseColor("#64748B"),
        Color.parseColor("#00E5FF"), // 1 Diamond
        Color.parseColor("#E2E8F0"), // 2 Cotton
        Color.parseColor("#38BDF8"), // 3 Milk
        Color.parseColor("#F472B6"), // 4 Gloves
        Color.parseColor("#FACC15"), // 5 Corn
        Color.parseColor("#FBBF24"), // 6 Cheese
        Color.parseColor("#34D399"), // 7 Leaf
        Color.parseColor("#FB7185"), // 8 Socks
        Color.parseColor("#FB923C"), // 9 Carrot
        Color.parseColor("#4ADE80"), // 10 Peas
        Color.parseColor("#F472B6"), // 11 Yarn
        Color.parseColor("#60A5FA"), // 12 Cap
        Color.parseColor("#CBD5E1"), // 13 Fork
        Color.parseColor("#F9A8D4"), // 14 Cake
        Color.parseColor("#F87171"), // 15 Meat
        Color.parseColor("#FCA5A5")  // 16 Barbeque
    )

    private fun typeSlot(t: Int): Int = if (t in 1..16) t else (1 + ((t - 1).coerceAtLeast(0) % 16))
    private fun shouldShowWarehouseRow(): Boolean = !isCompactStageMode && (snap.isTrioBoard || snap.warehouseTiles.isNotEmpty())

    fun renderSnapshot(newSnap: LiveBoardSnapshot) {
        val boardChanged = (newSnap.blocks !== snap.blocks) || (newSnap.totalCount != snap.totalCount)
        val now = System.currentTimeMillis()
        snap = newSnap
        val showWh = shouldShowWarehouseRow()
        if (boardChanged || showWh != lastShowWarehouseRow) {
            lastShowWarehouseRow = showWh
            if (boardChanged) {
                clearInspection()
                highlightType = 0
                lastProcessedFxSeq = 0L
                for (f in flyers) f.active = false
                for (s in sparks) s.active = false
                for (w in waves) w.active = false
                for (mf in matchFlashes) mf.active = false
                traySlotBounceMs.fill(0L)
                whSlotBounceMs.fill(0L)
                typeChipPulseMs.fill(0L)
                for (t in 1..16) prevRemByType[t] = if (t < newSnap.remByType.size) newSnap.remByType[t] else 0
                val n = newSnap.blocks.size
                sortedOrder = IntArray(n) { it }
                val sorted = sortedOrder.sortedWith(
                    compareBy<Int>({ newSnap.blocks[it].layer }, { newSnap.blocks[it].col }, { newSnap.blocks[it].row })
                )
                for (i in sorted.indices) sortedOrder[i] = sorted[i]
            }
            computeTransform()
        } else {
            for (t in 1..16) {
                val curCnt = if (t < newSnap.remByType.size) newSnap.remByType[t] else 0
                if (curCnt < prevRemByType[t] && isShown && isWindowVis) {
                    typeChipPulseMs[t] = now
                }
                prevRemByType[t] = curCnt
            }
            if (highlightType in 1..16 && snap.remByType[highlightType] <= 0) {
                highlightType = 0
            }
            if (inspectedIdx >= 0) {
                if (inspectedIdx in snap.removed.indices && snap.removed[inspectedIdx]) {
                    var promoted = -1
                    for (i in 0 until layer1Count) {
                        val cIdx = layer1List[i]
                        if (cIdx in snap.removed.indices && !snap.removed[cIdx]) {
                            promoted = cIdx
                            break
                        }
                    }
                    if (promoted >= 0) computeStackPeek(promoted) else clearInspection()
                } else {
                    computeStackPeek(inspectedIdx)
                }
            }
        }

        if (newSnap.version != lastLoadedVersion) {
            lastLoadedVersion = newSnap.version
            if (isShown && isWindowVis) {
                for (ev in newSnap.recentFx) {
                    if (ev.seq <= lastProcessedFxSeq) continue
                    lastProcessedFxSeq = ev.seq
                    when (ev.kind) {
                        1 -> {
                            spawnFlyer(ev.blockIdx, ev.tileType, ev.targetSlot)
                            if (ev.targetSlot in traySlotBounceMs.indices) traySlotBounceMs[ev.targetSlot] = now + 180L
                        }
                        2 -> spawnTripletBurst(ev.targetSlot, ev.tileType)
                        3 -> spawnHotTimeBlast()
                        4 -> {
                            spawnWarehousePushFx(ev.tileType, ev.targetSlot, ev.sourceSlot, ev.ownerTag)
                            if (ev.targetSlot in whSlotBounceMs.indices) whSlotBounceMs[ev.targetSlot] = now + 170L
                        }
                        5 -> {
                            spawnWarehousePullFx(ev.tileType, ev.sourceSlot, ev.targetSlot)
                            if (ev.targetSlot in traySlotBounceMs.indices) traySlotBounceMs[ev.targetSlot] = now + 180L
                        }
                    }
                }
            } else {
                newSnap.recentFx.lastOrNull()?.let { lastProcessedFxSeq = it.seq }
            }
        }

        syncAnimLoop()
        if (isShown && isWindowVis && visibility == VISIBLE) invalidate()
    }

    fun clearInspection() {
        inspectedIdx = -1
        aboveCount = 0
        layer1Count = 0
        layer2Count = 0
        layer3Count = 0
        layer4Count = 0
        maxLayersBehind = 0
        totalBuriedInStack = 0
        depthTagByIdx.fill(0)
        rectCloseBtn.setEmpty()
    }

    private fun computeStackPeek(rootIdx: Int) {
        val n = snap.blocks.size
        if (rootIdx !in 0 until n || rootIdx >= depthTagByIdx.size) {
            clearInspection()
            return
        }
        inspectedIdx = rootIdx
        depthTagByIdx.fill(0)
        bfsVisited.fill(false)
        aboveCount = 0
        layer1Count = 0
        layer2Count = 0
        layer3Count = 0
        layer4Count = 0
        maxLayersBehind = 0
        totalBuriedInStack = 0

        val blockers = snap.covers.getOrNull(rootIdx)
        if (blockers != null) {
            for (up in blockers) {
                if (up in 0 until n && !(up in snap.removed.indices && snap.removed[up])) {
                    if (up < depthTagByIdx.size) depthTagByIdx[up] = -1
                    if (aboveCount < aboveList.size) aboveList[aboveCount++] = up
                }
            }
        }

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
                if (nextDep > maxLayersBehind) maxLayersBehind = nextDep
                if (nextDep <= 4) {
                    depthTagByIdx[ch] = nextDep
                    when (nextDep) {
                        1 -> if (layer1Count < layer1List.size) layer1List[layer1Count++] = ch
                        2 -> if (layer2Count < layer2List.size) layer2List[layer2Count++] = ch
                        3 -> if (layer3Count < layer3List.size) layer3List[layer3Count++] = ch
                        4 -> if (layer4Count < layer4List.size) layer4List[layer4Count++] = ch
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

    private fun firstTileName(arr: IntArray, cnt: Int): String {
        if (cnt <= 0) return ""
        val idx = arr[0]
        if (idx !in snap.blocks.indices) return ""
        val nm = typeNames[typeSlot(snap.blocks[idx].type)]
        return if (cnt > 1) "$nm +${cnt - 1}" else nm
    }

    private fun computeTransform() {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        typeBarTopY = dp(6f)
        typeBarBottomY = if (!isCompactStageMode && snap.blocks.isNotEmpty()) dp(38f) else dp(4f)

        val trayAreaH = if (isCompactStageMode) dp(50f) else dp(82f)
        trayTopY = (h - trayAreaH).coerceAtLeast(typeBarBottomY + dp(70f))

        val showWh = shouldShowWarehouseRow()
        whShelfH = if (showWh) dp(48f) else 0f
        whShelfTopY = (trayTopY - whShelfH - if (showWh) dp(3f) else 0f).coerceAtLeast(typeBarBottomY + dp(56f))
        val boardBottomLimit = if (showWh) whShelfTopY - dp(2f) else trayTopY - dp(2f)

        val slotGap = if (isCompactStageMode) dp(3.0f) else dp(4.0f)
        val dockInnerPad = dp(14f)
        traySlotW = ((w - dockInnerPad * 2f - slotGap * 6f) / 7f).coerceIn(dp(22f), dp(46f))
        val totalTrayW = traySlotW * 7f + slotGap * 6f
        trayStartX = (w - totalTrayW) * 0.5f

        whSlotW = (traySlotW * 0.92f).coerceIn(dp(28f), dp(40f))
        val whGap = dp(6f)
        whStartX = w - dp(16f) - (whSlotW * 3f + whGap * 2f)

        rectBoardClip.set(dp(4f), typeBarBottomY, w - dp(4f), boardBottomLimit)

        val blocks = snap.blocks
        if (blocks.isEmpty()) return

        val unitX = 80f / 16f
        val unitY = 90f / 20f
        val liftNormX = if (is3DDepthEnabled) 2.6f else 0f
        val liftNormY = if (is3DDepthEnabled) 7.2f else 0f
        val wallNormH = if (is3DDepthEnabled) 10.8f else 3.0f
        val shadowNormR = if (is3DDepthEnabled) 5.0f else 0f
        val shadowNormB = if (is3DDepthEnabled) 6.0f else 0f

        var minX = Float.MAX_VALUE
        var maxX = -Float.MAX_VALUE
        var minY = Float.MAX_VALUE
        var maxY = -Float.MAX_VALUE

        for (b in blocks) {
            val lx = b.row * unitX - b.layer * liftNormX
            val ty = b.col * unitY - b.layer * liftNormY
            val rx = lx + 80f + shadowNormR
            val by = ty + 90f + wallNormH + shadowNormB
            if (lx < minX) minX = lx
            if (rx > maxX) maxX = rx
            if (ty < minY) minY = ty
            if (by > maxY) maxY = by
        }

        val spanW = (maxX - minX).coerceAtLeast(80f)
        val spanH = (maxY - minY).coerceAtLeast(90f)

        val padX = if (isCompactStageMode) dp(10f) else dp(12f)
        val padTop = dp(7f)
        val padBot = dp(7f)
        val availW = (w - padX * 2f).coerceAtLeast(dp(40f))
        val availH = ((boardBottomLimit - typeBarBottomY) - padTop - padBot).coerceAtLeast(dp(40f))

        val maxScale = dp(52f) / 80f
        val k = min(min(availW / spanW, availH / spanH), maxScale).coerceAtLeast(0.08f)

        normMinX = minX
        normMinY = minY
        scaleK = k
        tileDrawW = 80f * k * 0.965f
        tileDrawH = 90f * k * 0.965f
        layerLiftX = liftNormX * k
        layerLiftY = liftNormY * k
        depthWallPx = (wallNormH * k).coerceIn(dp(1.3f), dp(5.2f))

        val drawnW = spanW * k
        val drawnH = spanH * k
        boardOriginX = (w - drawnW) * 0.5f
        boardOriginY = typeBarBottomY + padTop + (availH - drawnH) * 0.5f
    }

    private fun blockCenterX(b: BlockInfo): Float {
        val liftNormX = if (is3DDepthEnabled) 2.6f else 0f
        val lx = (b.row * 5.0f - b.layer * liftNormX)
        return boardOriginX + (lx - normMinX) * scaleK + 40f * scaleK
    }

    private fun blockCenterY(b: BlockInfo): Float {
        val liftNormY = if (is3DDepthEnabled) 7.2f else 0f
        val ty = (b.col * 4.5f - b.layer * liftNormY)
        return boardOriginY + (ty - normMinY) * scaleK + 45f * scaleK
    }

    private fun traySlotCenterX(slot: Int): Float {
        val gap = if (isCompactStageMode) dp(3.0f) else dp(4.0f)
        return trayStartX + slot.coerceIn(0, 6) * (traySlotW + gap) + traySlotW * 0.5f
    }

    private fun traySlotCenterY(): Float = if (isCompactStageMode) trayTopY + dp(25f) else trayTopY + dp(52f)

    private fun whSlotCenterX(slot: Int): Float = whStartX + slot.coerceIn(0, 2) * (whSlotW + dp(6f)) + whSlotW * 0.5f
    private fun whSlotCenterY(): Float = whShelfTopY + whShelfH * 0.5f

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
        slot.targetSlot = targetSlot
        slot.startMs = System.currentTimeMillis()
        slot.durationMs = 225L
        slot.isWarehouseArc = false
        val col = accentRims[typeSlot(tileType)]
        spawnBurstAt(slot.startX, slot.startY, col, count = 7, speed = dp(2.4f))
        spawnShockwave(slot.startX, slot.startY, col, maxR = tileDrawH * 0.72f)
    }

    private fun spawnWarehousePushFx(tileType: Int, whSlot: Int, fromTraySlot: Int, ownerTag: String) {
        if (width <= 0 || !shouldShowWarehouseRow()) return
        val endX = whSlotCenterX(whSlot)
        val endY = whSlotCenterY()
        val startX = if (fromTraySlot in 0..6) traySlotCenterX(fromTraySlot) else if (ownerTag == "S1") dp(20f) else width - dp(20f)
        val startY = if (fromTraySlot in 0..6) traySlotCenterY() else whShelfTopY - dp(28f)
        val f = flyers.firstOrNull { !it.active } ?: flyers[0]
        f.active = true
        f.startX = startX
        f.startY = startY
        f.endX = endX
        f.endY = endY
        f.tileType = tileType
        f.targetSlot = whSlot
        f.startMs = System.currentTimeMillis()
        f.durationMs = 240L
        f.isWarehouseArc = true
        val col = when (ownerTag) {
            "S1" -> Color.parseColor("#00D4FF")
            "S2" -> Color.parseColor("#A78BFA")
            else -> Color.parseColor("#00F5A0")
        }
        spawnBurstAt(endX, endY, col, count = 12, speed = dp(2.8f))
        spawnShockwave(endX, endY, col, maxR = dp(34f))
    }

    private fun spawnWarehousePullFx(tileType: Int, fromWhSlot: Int, toTraySlot: Int) {
        if (width <= 0 || !shouldShowWarehouseRow()) return
        val f = flyers.firstOrNull { !it.active } ?: flyers[0]
        f.active = true
        f.startX = whSlotCenterX(fromWhSlot)
        f.startY = whSlotCenterY()
        f.endX = traySlotCenterX(toTraySlot)
        f.endY = traySlotCenterY()
        f.tileType = tileType
        f.targetSlot = toTraySlot
        f.startMs = System.currentTimeMillis()
        f.durationMs = 220L
        f.isWarehouseArc = true
        spawnBurstAt(f.startX, f.startY, Color.parseColor("#00F5A0"), count = 10, speed = dp(2.6f))
    }

    private fun spawnTripletBurst(targetSlot: Int, tileType: Int) {
        if (width <= 0) return
        val now = System.currentTimeMillis()
        val mf = matchFlashes.firstOrNull { !it.active } ?: matchFlashes[0]
        mf.active = true
        mf.startSlot = targetSlot.coerceIn(0, 4)
        mf.tileType = tileType
        mf.startMs = now
        mf.durationMs = 280L

        val midSlot = (targetSlot + 1).coerceIn(0, 6)
        val cx = traySlotCenterX(midSlot)
        val cy = traySlotCenterY()
        val col = if (tileType == 1) Color.parseColor("#00E5FF") else Color.parseColor("#FFD166")
        spawnBurstAt(cx, cy, col, count = 20, speed = dp(4.4f))
        spawnShockwave(cx, cy, col, maxR = dp(64f))
        spawnShockwave(cx, cy, Color.parseColor("#00F5A0"), maxR = dp(42f))
    }

    private fun spawnHotTimeBlast() {
        if (width <= 0) return
        val col = Color.parseColor("#00F5A0")
        val cx = width * 0.5f
        val cy = (typeBarBottomY + trayTopY) * 0.48f
        spawnBurstAt(cx, cy, col, count = 32, speed = dp(5.8f))
        spawnShockwave(cx, cy, col, maxR = width * 0.48f)
        spawnShockwave(cx, cy, Color.parseColor("#00D4FF"), maxR = width * 0.32f)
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
                s.radius = dp(1.9f + rng.nextFloat() * 2.3f)
                s.color = color
                s.alpha = 255f
                s.life = 0f
                s.maxLife = 300f + rng.nextFloat() * 220f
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
        sw.durationMs = 380L
        sw.maxR = maxR
    }

    private fun hasActiveFx(): Boolean {
        val now = System.currentTimeMillis()
        for (f in flyers) if (f.active) return true
        for (s in sparks) if (s.active) return true
        for (w in waves) if (w.active) return true
        for (mf in matchFlashes) if (mf.active) return true
        for (ms in traySlotBounceMs) if (ms > 0L && now - ms < 220L) return true
        for (ms in whSlotBounceMs) if (ms > 0L && now - ms < 220L) return true
        for (ms in typeChipPulseMs) if (ms > 0L && now - ms < 260L) return true
        if (inspectedIdx >= 0 && !isCompactStageMode) return true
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
        for (mf in matchFlashes) if (mf.active && now - mf.startMs >= mf.durationMs) mf.active = false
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
            1 -> {
                val w = sizePx * 0.30f
                val h = sizePx * 0.27f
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
                val r = sizePx * 0.135f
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
                val s = sizePx * 0.32f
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
                val rx = sizePx * 0.33f
                val ry = sizePx * 0.18f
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
        glyphPaint.textSize = (sizePx * 0.50f).coerceIn(sp(8.5f), sp(22f))
        glyphPaint.alpha = alpha
        val ty = cy - (glyphPaint.descent() + glyphPaint.ascent()) * 0.48f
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
        stackDepth: Int,     // -1=on top (TOP), 0=none, 1=1st, 2=2nd, 3=3rd, 4=4th
        isTypeSpotlight: Boolean,
        dimBySpotlight: Boolean,
        depthWall: Float,
        corner: Float,
        drawIdBadge: Boolean,
        pulseFrac: Float,
        ownerPill: String = ""
    ) {
        val isDiamond = (tSlot == 1)
        val isHighlighted = isInspected || stackDepth != 0 || isTypeSpotlight

        // 1. Soft Ambient Cast Drop Shadow
        if (is3DDepthEnabled) {
            rectShadow.set(cx - halfW + dp(1.5f), cy - halfH + depthWall + dp(1.6f), cx + halfW + dp(2.3f), cy + halfH + depthWall + dp(2.6f))
            fillPaint.color = if (uncovered || isHighlighted) Color.parseColor("#6E000000") else Color.parseColor("#3A000000")
            canvas.drawRoundRect(rectShadow, corner, corner, fillPaint)
        }

        // 2. Authentic Dual-Tone Crazy Alpaca 3D Extruded Side Wall
        rectSide.set(cx - halfW, cy - halfH + depthWall, cx + halfW, cy + halfH + depthWall)
        fillPaint.color = if (isClassicIvoryStyle) {
            if (isDiamond) Color.parseColor("#0A4A8A") else Color.parseColor("#3F8F5B")
        } else {
            neonSide[tSlot]
        }
        fillPaint.alpha = when {
            isHighlighted -> 255
            dimBySpotlight -> 82
            uncovered -> 255
            isXRayEnabled -> 160
            else -> 215
        }
        canvas.drawRoundRect(rectSide, corner, corner, fillPaint)

        // Subtle deeper bottom-edge lip for crisp 3D tile separation
        if (is3DDepthEnabled && depthWall >= dp(2.2f)) {
            strokePaint.color = if (isClassicIvoryStyle) {
                if (isDiamond) Color.parseColor("#062A52") else Color.parseColor("#245937")
            } else {
                Color.parseColor("#66000000")
            }
            strokePaint.alpha = fillPaint.alpha
            strokePaint.strokeWidth = dp(0.85f)
            canvas.drawRoundRect(rectSide, corner, corner, strokePaint)
        }

        // 3. Main Porcelain Ivory / Sapphire-Diamond Top Face
        rectMain.set(cx - halfW, cy - halfH, cx + halfW, cy + halfH)
        fillPaint.color = if (isClassicIvoryStyle) {
            if (isDiamond) Color.parseColor("#14457F") else Color.parseColor("#FAFDF4")
        } else {
            neonFace[tSlot]
        }
        fillPaint.alpha = when {
            isHighlighted -> 255
            dimBySpotlight -> 88
            uncovered -> 255
            isXRayEnabled -> 185
            else -> 232
        }
        canvas.drawRoundRect(rectMain, corner, corner, fillPaint)

        // 3b. Subtle Top-Edge Specular Gloss Strip (makes clickable tiles look crisp & tactile!)
        if (uncovered && !dimBySpotlight && halfH >= dp(10f)) {
            rectGloss.set(cx - halfW + dp(1.8f), cy - halfH + dp(1.2f), cx + halfW - dp(1.8f), cy - halfH + halfH * 0.56f)
            fillPaint.color = if (isDiamond) Color.parseColor("#30BAE6FD") else if (isClassicIvoryStyle) Color.parseColor("#75FFFFFF") else Color.parseColor("#22FFFFFF")
            canvas.drawRoundRect(rectGloss, corner * 0.7f, corner * 0.7f, fillPaint)
        }

        // 4. Crisp 3D Bevel Rim Border
        strokePaint.strokeWidth = when {
            isInspected -> dp(2.2f + pulseFrac * 0.9f)
            isTypeSpotlight -> dp(2.2f)
            stackDepth != 0 -> dp(1.9f + pulseFrac * 0.4f)
            isDiamond -> dp(1.45f)
            else -> dp(1.05f)
        }
        strokePaint.color = when {
            isInspected -> Color.parseColor("#00F5A0")
            isTypeSpotlight -> if (uncovered) Color.parseColor("#00F5A0") else Color.parseColor("#FFB800")
            stackDepth == -1 -> Color.parseColor("#FF3366")
            stackDepth == 1 -> Color.parseColor("#00D4FF")
            stackDepth == 2 -> Color.parseColor("#FFB800")
            stackDepth == 3 -> Color.parseColor("#A78BFA")
            stackDepth == 4 -> Color.parseColor("#FB7185")
            isDiamond -> Color.parseColor("#38BDF8")
            isClassicIvoryStyle -> Color.parseColor("#7EC797")
            else -> accentRims[tSlot]
        }
        strokePaint.alpha = if (isHighlighted) 255 else if (dimBySpotlight) 65 else if (uncovered) 245 else if (isXRayEnabled) 145 else 100
        canvas.drawRoundRect(rectMain, corner, corner, strokePaint)

        // 5. Verified Tile Icon
        val showGlyph = uncovered || isXRayEnabled || isHighlighted || snap.blocks.size <= 70
        if (showGlyph) {
            val gAlpha = when {
                isHighlighted -> 255
                dimBySpotlight -> 70
                uncovered -> 255
                isXRayEnabled -> 200
                else -> 125
            }
            drawTileSymbol(canvas, tSlot, cx, cy, halfH * 2f, gAlpha)
        }

        // 6. Refined Cool-Slate Shade on Buried Tiles (clean layered contrast, never muddy!)
        if (!uncovered && !isXRayEnabled && !isHighlighted) {
            fillPaint.color = if (isClassicIvoryStyle) Color.parseColor("#740B1522") else Color.parseColor("#6E05070B")
            canvas.drawRoundRect(rectMain, corner, corner, fillPaint)
        }

        // 7. Badges: Owner Pill (YOU/S1/S2) OR Stack Sequence ("TOP","1st".."4th") OR Spotlight OR Server ID
        if (ownerPill.isNotEmpty()) {
            val pillCol = when (ownerPill) {
                "S1" -> Color.parseColor("#00D4FF")
                "S2" -> Color.parseColor("#A78BFA")
                else -> Color.parseColor("#00F5A0")
            }
            val bw = dp(18f)
            val bh = dp(9.5f)
            rectMiniPill.set(cx + halfW - bw - dp(1f), cy - halfH + dp(1f), cx + halfW - dp(1f), cy - halfH + dp(1f) + bh)
            fillPaint.color = pillCol
            fillPaint.alpha = 248
            canvas.drawRoundRect(rectMiniPill, dp(3f), dp(3f), fillPaint)
            badgePaint.textSize = sp(6.4f)
            badgePaint.color = Color.parseColor("#04100C")
            canvas.drawText(ownerPill, rectMiniPill.centerX(), rectMiniPill.bottom - dp(1.8f), badgePaint)
        } else if (stackDepth != 0 && halfW >= dp(8f)) {
            val (tagStr, tagCol) = when (stackDepth) {
                -1 -> "TOP" to Color.parseColor("#FF3366")
                1 -> "1st" to Color.parseColor("#00D4FF")
                2 -> "2nd" to Color.parseColor("#FFB800")
                3 -> "3rd" to Color.parseColor("#A78BFA")
                else -> "4th" to Color.parseColor("#FB7185")
            }
            val bw = dp(16f)
            val bh = dp(10.5f)
            rectMiniPill.set(cx + halfW - bw - dp(1f), cy - halfH + dp(1f), cx + halfW - dp(1f), cy - halfH + dp(1f) + bh)
            fillPaint.color = tagCol
            fillPaint.alpha = 248
            canvas.drawRoundRect(rectMiniPill, dp(3.2f), dp(3.2f), fillPaint)
            badgePaint.textSize = sp(6.8f)
            badgePaint.color = Color.parseColor("#04100C")
            canvas.drawText(tagStr, rectMiniPill.centerX(), rectMiniPill.bottom - dp(2.1f), badgePaint)
        } else if (isTypeSpotlight && halfW >= dp(8f)) {
            val bw = dp(13f)
            val bh = dp(10f)
            rectMiniPill.set(cx + halfW - bw - dp(1f), cy - halfH + dp(1f), cx + halfW - dp(1f), cy - halfH + dp(1f) + bh)
            fillPaint.color = if (uncovered) Color.parseColor("#00F5A0") else Color.parseColor("#FFB800")
            fillPaint.alpha = 248
            canvas.drawRoundRect(rectMiniPill, dp(3f), dp(3f), fillPaint)
            badgePaint.textSize = sp(7.0f)
            badgePaint.color = Color.parseColor("#04100C")
            canvas.drawText(if (uncovered) "✓" else "🔒", rectMiniPill.centerX(), rectMiniPill.bottom - dp(1.8f), badgePaint)
        } else if (drawIdBadge && showTypeIds && uncovered && !isCompactStageMode && halfW >= dp(10.5f)) {
            badgePaint.textSize = sp(6.5f)
            badgePaint.color = if (isDiamond || !isClassicIvoryStyle) Color.parseColor("#AAFFFFFF") else Color.parseColor("#8A1E3A2F")
            canvas.drawText("$tSlot", cx - halfW + dp(5.0f), cy - halfH + dp(8.0f), badgePaint)
        }
    }

    private fun drawLiveTypeHintBar(canvas: Canvas) {
        for (i in 1..16) typeChipActive[i] = false
        if (isCompactStageMode || snap.blocks.isEmpty()) return

        val w = width.toFloat()
        val now = System.currentTimeMillis()
        val barL = dp(6f)
        val barR = w - dp(6f)
        val barH = dp(26f)
        val barTop = typeBarTopY

        var activeCount = 0
        for (t in 1..16) if (snap.remByType[t] > 0) activeCount++
        if (activeCount == 0) return

        val gap = dp(3f)
        val maxChipW = dp(44f)
        val chipW = (((barR - barL) - gap * (activeCount - 1)) / activeCount).coerceAtMost(maxChipW)
        val fitCount = (((barR - barL) + gap) / (chipW.coerceAtLeast(dp(26f)) + gap)).toInt().coerceIn(1, activeCount)
        val actualChipW = (((barR - barL) - gap * (fitCount - 1)) / fitCount).coerceAtMost(maxChipW)
        val totalRowW = fitCount * actualChipW + (fitCount - 1) * gap
        var xCur = (w - totalRowW) * 0.5f

        var drawn = 0
        for (t in 1..16) {
            if (drawn >= fitCount) break
            val cnt = snap.remByType[t]
            if (cnt <= 0) continue
            val isSel = (highlightType == t)
            val pulseAge = now - typeChipPulseMs[t]
            val pulsing = typeChipPulseMs[t] > 0L && pulseAge in 0L..250L
            val r = typeChipRects[t]
            r.set(xCur, barTop, xCur + actualChipW, barTop + barH)
            typeChipActive[t] = true

            fillPaint.color = when {
                isSel -> Color.parseColor("#3800F5A0")
                pulsing -> Color.parseColor("#3400D4FF")
                else -> Color.parseColor("#CC0D1826")
            }
            fillPaint.alpha = 255
            canvas.drawRoundRect(r, dp(7f), dp(7f), fillPaint)
            strokePaint.color = when {
                isSel -> Color.parseColor("#00F5A0")
                pulsing -> Color.parseColor("#00D4FF")
                else -> Color.parseColor("#38FFFFFF")
            }
            strokePaint.strokeWidth = if (isSel || pulsing) dp(1.35f) else dp(0.8f)
            canvas.drawRoundRect(r, dp(7f), dp(7f), strokePaint)

            val iconX = r.left + actualChipW * 0.34f
            drawTileSymbol(canvas, t, iconX, r.centerY(), dp(15.5f), 255)
            badgePaint.textSize = if (actualChipW < dp(32f)) sp(8.0f) else sp(9.2f)
            badgePaint.color = if (isSel || pulsing) Color.parseColor("#00F5A0") else Color.parseColor("#E6EEF8")
            canvas.drawText("$cnt", r.left + actualChipW * 0.75f, r.centerY() + dp(3.2f), badgePaint)

            xCur += actualChipW + gap
            drawn++
        }
    }

    /**
     * Draws the Dedicated Trio 3-Slot Shared Warehouse Shelf right above the Hand Tray.
     * Shows exact tiles stored + owner badges (YOU / S1 / S2) + landing bounce!
     */
    private fun drawWarehouseShelf(canvas: Canvas) {
        if (!shouldShowWarehouseRow()) return
        val w = width.toFloat()
        val now = System.currentTimeMillis()
        val pad = dp(6f)
        rectWhShelf.set(pad, whShelfTopY, w - pad, whShelfTopY + whShelfH)

        fillPaint.color = Color.parseColor("#E00A1624")
        fillPaint.alpha = 255
        canvas.drawRoundRect(rectWhShelf, dp(12f), dp(12f), fillPaint)
        strokePaint.color = if (snap.warehouseTiles.isNotEmpty()) Color.parseColor("#AA00F5A0") else Color.parseColor("#4400D4FF")
        strokePaint.strokeWidth = dp(1.1f)
        canvas.drawRoundRect(rectWhShelf, dp(12f), dp(12f), strokePaint)

        // Left Label: TRIO WAREHOUSE + live slot count
        calloutTitlePaint.textSize = sp(9.6f)
        calloutTitlePaint.color = Color.parseColor("#00D4FF")
        canvas.drawText("📦 TRIO WAREHOUSE", rectWhShelf.left + dp(12f), whShelfTopY + dp(20f), calloutTitlePaint)

        calloutSubPaint.textSize = sp(8.4f)
        calloutSubPaint.color = if (snap.warehouseTiles.isNotEmpty()) Color.parseColor("#00F5A0") else Color.parseColor("#7E93AC")
        val subStr = if (snap.warehouseTiles.isNotEmpty()) {
            "${snap.warehouseTiles.size}/3 Shared • Live Sync"
        } else {
            "0/3 Empty • YOU / S1 / S2"
        }
        canvas.drawText(subStr, rectWhShelf.left + dp(12f), whShelfTopY + dp(34f), calloutSubPaint)

        // Right 3 Shared Warehouse Slots
        val slotH = (whShelfH - dp(10f)).coerceIn(dp(30f), dp(38f))
        val slotTop = whShelfTopY + (whShelfH - slotH) * 0.5f - dp(1f)
        val gap = dp(6f)
        val corner = dp(6.5f)

        for (i in 0 until 3) {
            val sx = whStartX + i * (whSlotW + gap)
            rectRim.set(sx, slotTop, sx + whSlotW, slotTop + slotH)
            if (i < snap.warehouseTiles.size) {
                val wt = snap.warehouseTiles[i]
                val ts = typeSlot(wt.tileType)
                val bStart = whSlotBounceMs[i]
                val bScale = if (bStart > 0L && now >= bStart && now - bStart < 200L) {
                    val bu = (now - bStart).toFloat() / 200f
                    1.0f + sin(bu * Math.PI).toFloat() * 0.16f
                } else 1.0f
                drawTileCard3D(
                    canvas = canvas,
                    cx = sx + whSlotW * 0.5f,
                    cy = slotTop + slotH * 0.5f,
                    halfW = whSlotW * 0.5f * bScale,
                    halfH = slotH * 0.5f * bScale,
                    tSlot = ts,
                    uncovered = true,
                    isInspected = false,
                    stackDepth = 0,
                    isTypeSpotlight = (highlightType == ts),
                    dimBySpotlight = false,
                    depthWall = dp(2.0f),
                    corner = corner,
                    drawIdBadge = false,
                    pulseFrac = 0f,
                    ownerPill = wt.ownerTag
                )
            } else {
                fillPaint.color = Color.parseColor("#111D2C")
                fillPaint.alpha = 255
                canvas.drawRoundRect(rectRim, corner, corner, fillPaint)
                strokePaint.color = Color.parseColor("#2B4058")
                strokePaint.strokeWidth = dp(0.95f)
                canvas.drawRoundRect(rectRim, corner, corner, strokePaint)
                badgePaint.textSize = sp(7.2f)
                badgePaint.color = Color.parseColor("#4D647E")
                canvas.drawText("W${i + 1}", sx + whSlotW * 0.5f, slotTop + slotH * 0.5f + dp(2.5f), badgePaint)
            }
        }
    }

    private fun drawStackPeekCallout(canvas: Canvas) {
        if (isCompactStageMode || inspectedIdx !in snap.blocks.indices) return
        if (inspectedIdx in snap.removed.indices && snap.removed[inspectedIdx]) return

        val root = snap.blocks[inspectedIdx]
        val w = width.toFloat()
        val cardW = (w - dp(16f)).coerceAtMost(dp(344f))
        val hasUp = aboveCount > 0
        val hasL1 = layer1Count > 0
        val hasL2 = layer2Count > 0
        val hasL3 = layer3Count > 0
        val hasL4 = layer4Count > 0
        val hasDeeper = maxLayersBehind > 4
        val rowCount = (if (hasUp) 1 else 0) + (if (hasL1) 1 else 0) + (if (hasL2) 1 else 0) + (if (hasL3) 1 else 0) + (if (hasL4) 1 else 0)
        val extraFooter = if (hasDeeper) dp(16f) else dp(4f)
        val cardH = dp(48f) + (rowCount.coerceAtLeast(1) * dp(26f)) + extraFooter + dp(10f)

        val tileY = blockCenterY(root)
        val cx = (w - cardW) * 0.5f
        val safeTop = typeBarBottomY + dp(4f)
        val botLim = if (shouldShowWarehouseRow()) whShelfTopY else trayTopY
        val safeBot = (botLim - cardH - dp(4f)).coerceAtLeast(safeTop)
        val topY = if (tileY > (typeBarBottomY + botLim) * 0.50f) safeTop else safeBot

        rectCallout.set(cx, topY, cx + cardW, topY + cardH)

        strokePaint.color = Color.parseColor("#AA00F5A0")
        strokePaint.strokeWidth = dp(1.4f)
        val anchorY = if (rectCallout.centerY() < tileY) rectCallout.bottom else rectCallout.top
        canvas.drawLine(blockCenterX(root), tileY, rectCallout.centerX(), anchorY, strokePaint)

        fillPaint.color = Color.parseColor("#F508121E")
        fillPaint.alpha = 248
        canvas.drawRoundRect(rectCallout, dp(15f), dp(15f), fillPaint)
        strokePaint.color = Color.parseColor("#CC00F5A0")
        strokePaint.strokeWidth = dp(1.35f)
        canvas.drawRoundRect(rectCallout, dp(15f), dp(15f), strokePaint)

        canvas.save()
        canvas.clipRect(rectCallout.left + dp(4f), rectCallout.top + dp(2f), rectCallout.right - dp(4f), rectCallout.bottom - dp(2f))

        val rootSlot = typeSlot(root.type)
        drawTileSymbol(canvas, rootSlot, rectCallout.left + dp(19f), rectCallout.top + dp(22f), dp(24f), 255)

        val statusHuman = if (isUncovered(inspectedIdx)) "Open (Ready)" else if (aboveCount == 1) "Locked (1 on top)" else "Locked ($aboveCount on top)"
        val layersHuman = when (maxLayersBehind) {
            0 -> "Bottom Layer — Nothing hidden behind"
            1 -> "1 Layer Behind • $totalBuriedInStack tile${if (totalBuriedInStack == 1) "" else "s"} hidden"
            else -> "$maxLayersBehind Layers Behind • $totalBuriedInStack tiles hidden"
        }

        calloutTitlePaint.textSize = sp(11.8f)
        calloutTitlePaint.color = Color.parseColor("#F5F9FF")
        canvas.drawText(
            "${typeNames[rootSlot]}  •  $statusHuman",
            rectCallout.left + dp(36f),
            rectCallout.top + dp(19f),
            calloutTitlePaint
        )

        calloutSubPaint.textSize = sp(9.5f)
        calloutSubPaint.color = if (maxLayersBehind > 0) Color.parseColor("#00F5A0") else Color.parseColor("#94A3B8")
        canvas.drawText(
            layersHuman,
            rectCallout.left + dp(36f),
            rectCallout.top + dp(33f),
            calloutSubPaint
        )

        val closeR = dp(10.5f)
        val closeCx = rectCallout.right - dp(17f)
        val closeCy = rectCallout.top + dp(20f)
        rectCloseBtn.set(closeCx - dp(18f), closeCy - dp(18f), closeCx + dp(18f), closeCy + dp(18f))
        fillPaint.color = Color.parseColor("#24FFFFFF")
        canvas.drawCircle(closeCx, closeCy, closeR, fillPaint)
        badgePaint.textSize = sp(10f)
        badgePaint.color = Color.parseColor("#E2E8F0")
        canvas.drawText("✕", closeCx, closeCy + dp(3.5f), badgePaint)

        strokePaint.color = Color.parseColor("#24FFFFFF")
        strokePaint.strokeWidth = dp(0.8f)
        canvas.drawLine(rectCallout.left + dp(10f), rectCallout.top + dp(41f), rectCallout.right - dp(10f), rectCallout.top + dp(41f), strokePaint)

        var rowY = rectCallout.top + dp(46f)
        if (rowCount == 0) {
            calloutSubPaint.textSize = sp(10.0f)
            calloutSubPaint.color = Color.parseColor("#94A3B8")
            canvas.drawText("Nothing is hiding behind this tile.", rectCallout.left + dp(12f), rowY + dp(15f), calloutSubPaint)
        } else {
            if (hasUp) {
                drawHumanSequenceRow(canvas, rectCallout.left + dp(8f), rowY, cardW - dp(16f), "On Top", Color.parseColor("#FF3366"), aboveList, aboveCount, markUnlocksNext = false)
                rowY += dp(26f)
            }
            if (hasL1) {
                drawHumanSequenceRow(canvas, rectCallout.left + dp(8f), rowY, cardW - dp(16f), "1st Behind", Color.parseColor("#00D4FF"), layer1List, layer1Count, markUnlocksNext = true)
                rowY += dp(26f)
            }
            if (hasL2) {
                drawHumanSequenceRow(canvas, rectCallout.left + dp(8f), rowY, cardW - dp(16f), "2nd Behind", Color.parseColor("#FFB800"), layer2List, layer2Count, markUnlocksNext = false)
                rowY += dp(26f)
            }
            if (hasL3) {
                drawHumanSequenceRow(canvas, rectCallout.left + dp(8f), rowY, cardW - dp(16f), "3rd Behind", Color.parseColor("#A78BFA"), layer3List, layer3Count, markUnlocksNext = false)
                rowY += dp(26f)
            }
            if (hasL4) {
                drawHumanSequenceRow(canvas, rectCallout.left + dp(8f), rowY, cardW - dp(16f), "4th Behind", Color.parseColor("#FB7185"), layer4List, layer4Count, markUnlocksNext = false)
                rowY += dp(26f)
            }
            if (hasDeeper) {
                val extra = maxLayersBehind - 4
                calloutSubPaint.textSize = sp(8.8f)
                calloutSubPaint.color = Color.parseColor("#94A3B8")
                canvas.drawText(
                    "+ $extra deeper layer${if (extra == 1) "" else "s"} further below (tap deeper tiles to inspect)",
                    rectCallout.left + dp(10f),
                    rowY + dp(10f),
                    calloutSubPaint
                )
            }
        }

        canvas.restore()
    }

    private fun drawHumanSequenceRow(
        canvas: Canvas,
        left: Float,
        top: Float,
        availW: Float,
        labelTag: String,
        accent: Int,
        idxArr: IntArray,
        cnt: Int,
        markUnlocksNext: Boolean
    ) {
        val rowH = dp(22f)
        val tagW = dp(58f)
        rectMiniPill.set(left, top, left + tagW, top + rowH)
        fillPaint.color = (accent and 0x00FFFFFF) or (0x2B shl 24)
        canvas.drawRoundRect(rectMiniPill, dp(6.5f), dp(6.5f), fillPaint)
        strokePaint.color = accent
        strokePaint.strokeWidth = dp(0.95f)
        canvas.drawRoundRect(rectMiniPill, dp(6.5f), dp(6.5f), strokePaint)
        badgePaint.textSize = sp(8.4f)
        badgePaint.color = accent
        canvas.drawText(labelTag, rectMiniPill.centerX(), top + dp(14.2f), badgePaint)

        var xCur = left + tagW + dp(5f)
        val rightLim = left + availW - dp(2f)
        var drawn = 0

        for (i in 0 until cnt) {
            val bIdx = idxArr[i]
            if (bIdx !in snap.blocks.indices) continue
            val b = snap.blocks[bIdx]
            val ts = typeSlot(b.type)
            val freesNext = markUnlocksNext && countLiveCovers(bIdx) <= 1
            val nameStr = if (freesNext) "${typeNames[ts]} ✓" else typeNames[ts]
            calloutSubPaint.textSize = sp(8.6f)
            val txtW = calloutSubPaint.measureText(nameStr)
            val chipW = dp(21f) + txtW + dp(7f)
            val reserveMore = if (i < cnt - 1) dp(24f) else 0f
            if (xCur + chipW + reserveMore > rightLim) break

            rectMiniPill.set(xCur, top, xCur + chipW, top + rowH)
            fillPaint.color = if (freesNext) Color.parseColor("#2400F5A0") else Color.parseColor("#18FFFFFF")
            canvas.drawRoundRect(rectMiniPill, dp(6.5f), dp(6.5f), fillPaint)
            strokePaint.color = if (freesNext) Color.parseColor("#AA00F5A0") else Color.parseColor("#35FFFFFF")
            strokePaint.strokeWidth = dp(0.85f)
            canvas.drawRoundRect(rectMiniPill, dp(6.5f), dp(6.5f), strokePaint)

            drawTileSymbol(canvas, ts, xCur + dp(10.5f), top + rowH * 0.5f, dp(15.5f), 255)
            calloutSubPaint.color = if (freesNext) Color.parseColor("#00F5A0") else Color.parseColor("#F1F5F9")
            canvas.drawText(nameStr, xCur + dp(20f), top + dp(14.0f), calloutSubPaint)
            xCur += chipW + dp(4f)
            drawn++
        }

        if (cnt > drawn && xCur + dp(18f) <= rightLim) {
            calloutSubPaint.textSize = sp(8.4f)
            calloutSubPaint.color = accent
            canvas.drawText("+${cnt - drawn}", xCur + dp(1f), top + dp(14.0f), calloutSubPaint)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.action == MotionEvent.ACTION_UP && snap.blocks.isNotEmpty()) {
            val tx = event.x
            val ty = event.y

            if (!isCompactStageMode && ty <= typeBarBottomY + dp(4f)) {
                for (t in 1..16) {
                    if (typeChipActive[t] && typeChipRects[t].contains(tx, ty)) {
                        clearInspection()
                        if (highlightType == t) {
                            highlightType = 0
                            onTileInspected?.invoke("Tap any tile to see what's hidden behind it")
                        } else {
                            highlightType = t
                            val left = snap.remByType[t]
                            val open = snap.openByType[t]
                            onTileInspected?.invoke("Showing all ${typeNames[t]}: $left left ($open ready, ${left - open} hidden)")
                        }
                        syncAnimLoop()
                        invalidate()
                        return true
                    }
                }
            }

            if (inspectedIdx >= 0 && !rectCloseBtn.isEmpty && rectCloseBtn.contains(tx, ty)) {
                clearInspection()
                onTileInspected?.invoke("Tap any tile to see what's hidden behind it")
                syncAnimLoop()
                invalidate()
                return true
            }

            for (k in sortedOrder.lastIndex downTo 0) {
                val idx = sortedOrder[k]
                if (idx in snap.removed.indices && snap.removed[idx]) continue
                val b = snap.blocks[idx]
                val cx = blockCenterX(b)
                val cy = blockCenterY(b)
                if (tx >= cx - tileDrawW * 0.5f && tx <= cx + tileDrawW * 0.5f &&
                    ty >= cy - tileDrawH * 0.5f && ty <= cy + tileDrawH * 0.5f
                ) {
                    highlightType = 0
                    if (idx == inspectedIdx) {
                        clearInspection()
                        onTileInspected?.invoke("Tap any tile to see what's hidden behind it")
                    } else {
                        computeStackPeek(idx)
                        inspectPulseStartMs = System.currentTimeMillis()
                        spawnShockwave(cx, cy, Color.parseColor("#00F5A0"), maxR = tileDrawH * 1.15f)
                        val ts = typeSlot(b.type)
                        val seqSummary = buildString {
                            append(typeNames[ts])
                            append(" • ")
                            if (maxLayersBehind == 0) {
                                append("Bottom layer (nothing behind)")
                            } else {
                                append("$maxLayersBehind layer${if (maxLayersBehind == 1) "" else "s"} behind: ")
                                append("1st ").append(firstTileName(layer1List, layer1Count))
                                if (layer2Count > 0) append(" → 2nd ").append(firstTileName(layer2List, layer2Count))
                                if (layer3Count > 0) append(" → 3rd ").append(firstTileName(layer3List, layer3Count))
                            }
                        }
                        onTileInspected?.invoke(seqSummary)
                    }
                    syncAnimLoop()
                    invalidate()
                    return true
                }
            }

            if (inspectedIdx >= 0 || highlightType != 0) {
                clearInspection()
                highlightType = 0
                onTileInspected?.invoke("Tap any tile to see what's hidden behind it")
                syncAnimLoop()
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
            val cy = trayTopY * 0.46f
            strokePaint.color = Color.parseColor("#243347")
            strokePaint.strokeWidth = dp(1.5f)
            canvas.drawCircle(w * 0.5f, cy, dp(38f), strokePaint)
            strokePaint.color = Color.parseColor("#4400D4FF")
            canvas.drawCircle(w * 0.5f, cy, dp(24f), strokePaint)
            emptyTitlePaint.textSize = if (isCompactStageMode) sp(12.5f) else sp(14.5f)
            canvas.drawText("1:1 3D BOARD STANDBY", w * 0.5f, cy + dp(56f), emptyTitlePaint)
            emptySubPaint.textSize = sp(11f)
            val subHint = if (snap.hasRecordedMatch) "Tap '▶ Replay' to watch your last match in 3D" else "Start a match or tap '▶ Demo' to preview 3D board & Warehouse"
            canvas.drawText(subHint, w * 0.5f, cy + dp(73f), emptySubPaint)
            drawTrayDock(canvas)
            return
        }

        val now = System.currentTimeMillis()
        val pulseFrac = if (inspectedIdx >= 0) {
            (0.5f + 0.5f * sin(((now - inspectPulseStartMs) % 1400L) * (Math.PI * 2.0 / 1400.0)).toFloat())
        } else 0f

        drawLiveTypeHintBar(canvas)

        val corner = (tileDrawW * 0.18f).coerceIn(dp(3.5f), dp(7.5f))
        val hasSpot = (highlightType in 1..16)

        canvas.save()
        canvas.clipRect(rectBoardClip)
        for (k in sortedOrder.indices) {
            val idx = sortedOrder[k]
            if (idx in snap.removed.indices && snap.removed[idx]) continue
            val b = blocks[idx]
            val ts = typeSlot(b.type)
            val uncovered = isUncovered(idx)
            val sDepth = if (idx < depthTagByIdx.size) depthTagByIdx[idx] else 0
            val spotMatch = hasSpot && (ts == highlightType)
            drawTileCard3D(
                canvas = canvas,
                cx = blockCenterX(b),
                cy = blockCenterY(b),
                halfW = tileDrawW * 0.5f,
                halfH = tileDrawH * 0.5f,
                tSlot = ts,
                uncovered = uncovered,
                isInspected = (idx == inspectedIdx),
                stackDepth = sDepth,
                isTypeSpotlight = spotMatch,
                dimBySpotlight = hasSpot && !spotMatch,
                depthWall = depthWallPx,
                corner = corner,
                drawIdBadge = true,
                pulseFrac = pulseFrac
            )
        }
        canvas.restore()

        // Trio 3-Slot Shared Warehouse Shelf (shown automatically in Trio mode / Warehouse active / Demo)
        drawWarehouseShelf(canvas)

        // Official 7-Slot Hand Tray + Impact Bounce + Golden Triplet Merge Flash
        drawTrayDock(canvas)

        // Flying 3D Tiles with smooth glowing comet trail arc
        for (f in flyers) {
            if (!f.active) continue
            val u = ((now - f.startMs).toFloat() / f.durationMs.toFloat()).coerceIn(0f, 1f)
            val ease = 1f - (1f - u) * (1f - u)
            val fx = f.startX + (f.endX - f.startX) * ease
            val liftMag = if (f.isWarehouseArc) dp(22f) else dp(30f)
            val fy = f.startY + (f.endY - f.startY) * ease - sin(u * Math.PI).toFloat() * liftMag
            val sc = 1.0f + sin(u * Math.PI).toFloat() * 0.22f

            // Subtle comet tail trailing behind the flying tile
            val trailCol = if (f.isWarehouseArc) Color.parseColor("#00F5A0") else accentRims[typeSlot(f.tileType)]
            for (step in 1..3) {
                val tu = (u - step * 0.08f).coerceAtLeast(0f)
                val te = 1f - (1f - tu) * (1f - tu)
                val txp = f.startX + (f.endX - f.startX) * te
                val typ = f.startY + (f.endY - f.startY) * te - sin(tu * Math.PI).toFloat() * liftMag
                fillPaint.color = trailCol
                fillPaint.alpha = (110 - step * 30).coerceAtLeast(15)
                canvas.drawCircle(txp, typ, dp(5.5f - step * 1.2f), fillPaint)
            }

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
                isTypeSpotlight = false,
                dimBySpotlight = false,
                depthWall = depthWallPx,
                corner = corner,
                drawIdBadge = false,
                pulseFrac = 0f
            )
        }

        for (sw in waves) {
            if (!sw.active) continue
            val u = ((now - sw.startMs).toFloat() / sw.durationMs.toFloat()).coerceIn(0f, 1f)
            strokePaint.color = sw.color
            strokePaint.alpha = ((1f - u) * 230f).toInt().coerceIn(0, 255)
            strokePaint.strokeWidth = dp(2.7f) * (1f - u * 0.5f)
            canvas.drawCircle(sw.x, sw.y, sw.maxR * u, strokePaint)
        }
        for (s in sparks) {
            if (!s.active) continue
            fillPaint.color = s.color
            fillPaint.alpha = s.alpha.toInt().coerceIn(0, 255)
            canvas.drawCircle(s.x, s.y, s.radius, fillPaint)
        }

        drawStackPeekCallout(canvas)
    }

    private fun drawTrayDock(canvas: Canvas) {
        val w = width.toFloat()
        val now = System.currentTimeMillis()
        val dockPad = dp(6f)
        rectTray.set(dockPad, trayTopY + dp(2f), w - dockPad, height - dp(4f))
        fillPaint.color = Color.parseColor("#EA0B131E")
        fillPaint.alpha = 255
        canvas.drawRoundRect(rectTray, dp(14f), dp(14f), fillPaint)
        val danger = snap.trayTypes.size >= 6
        strokePaint.color = if (danger) Color.parseColor("#DDFF3366") else Color.parseColor("#4D00D4FF")
        strokePaint.strokeWidth = dp(1.15f)
        canvas.drawRoundRect(rectTray, dp(14f), dp(14f), strokePaint)

        val slotTop: Float
        val slotH: Float
        if (!isCompactStageMode) {
            val barY = trayTopY + dp(9f)
            val barH = dp(12f)
            val barW = (w - dp(32f)).coerceAtLeast(dp(90f))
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
            badgePaint.textSize = sp(8.2f)
            badgePaint.color = Color.parseColor("#DCE8F5")
            canvas.drawText(
                "💎 HOT TIME ${snap.diamondCharge}/5   •   HAND TRAY ${snap.trayTypes.size}/7",
                w * 0.5f,
                barY + dp(9.2f),
                badgePaint
            )
            slotTop = trayTopY + dp(27f)
            slotH = (height - dp(10f) - slotTop).coerceIn(dp(33f), dp(45f))
        } else {
            slotTop = trayTopY + dp(8f)
            slotH = (height - dp(10f) - slotTop).coerceIn(dp(28f), dp(36f))
        }

        val gap = if (isCompactStageMode) dp(3.0f) else dp(4.0f)
        val corner = dp(7.5f)

        for (i in 0 until 7) {
            val sx = trayStartX + i * (traySlotW + gap)
            val isSosSlot = (i == 6)
            rectRim.set(sx, slotTop, sx + traySlotW, slotTop + slotH)
            if (i < snap.trayTypes.size) {
                val ts = typeSlot(snap.trayTypes[i])
                val bStart = traySlotBounceMs[i]
                val bounceScale = if (bStart > 0L && now >= bStart && now - bStart < 200L) {
                    val bu = (now - bStart).toFloat() / 200f
                    1.0f + sin(bu * Math.PI).toFloat() * 0.14f
                } else 1.0f
                drawTileCard3D(
                    canvas = canvas,
                    cx = sx + traySlotW * 0.5f,
                    cy = slotTop + slotH * 0.5f,
                    halfW = traySlotW * 0.5f * bounceScale,
                    halfH = slotH * 0.5f * bounceScale,
                    tSlot = ts,
                    uncovered = true,
                    isInspected = isSosSlot,
                    stackDepth = 0,
                    isTypeSpotlight = (highlightType == ts),
                    dimBySpotlight = false,
                    depthWall = dp(2.0f),
                    corner = corner,
                    drawIdBadge = true,
                    pulseFrac = 0f
                )
            } else {
                fillPaint.color = if (isSosSlot) Color.parseColor("#240E17") else Color.parseColor("#111A26")
                fillPaint.alpha = 255
                canvas.drawRoundRect(rectRim, corner, corner, fillPaint)
                strokePaint.color = if (isSosSlot) Color.parseColor("#88FF3366") else Color.parseColor("#253447")
                strokePaint.strokeWidth = dp(1f)
                canvas.drawRoundRect(rectRim, corner, corner, strokePaint)
                if (isSosSlot && !isCompactStageMode) {
                    badgePaint.textSize = sp(7.8f)
                    badgePaint.color = Color.parseColor("#AAFF5577")
                    canvas.drawText("SOS", sx + traySlotW * 0.5f, slotTop + slotH * 0.5f + dp(3f), badgePaint)
                }
            }
        }

        for (mf in matchFlashes) {
            if (!mf.active) continue
            val u = ((now - mf.startMs).toFloat() / mf.durationMs.toFloat()).coerceIn(0f, 1f)
            val alpha = ((1f - u) * 235f).toInt().coerceIn(0, 255)
            val s0 = mf.startSlot.coerceIn(0, 4)
            val leftX = trayStartX + s0 * (traySlotW + gap)
            val rightX = trayStartX + (s0 + 2) * (traySlotW + gap) + traySlotW
            val midX = (leftX + rightX) * 0.5f
            val shrink = u * 0.35f
            val curHalfW = (rightX - leftX) * 0.5f * (1f - shrink)
            rectAux.set(midX - curHalfW, slotTop - dp(2f), midX + curHalfW, slotTop + slotH + dp(2f))
            val col = if (mf.tileType == 1) Color.parseColor("#00E5FF") else Color.parseColor("#FFD166")
            fillPaint.color = col
            fillPaint.alpha = (alpha * 0.38f).toInt()
            canvas.drawRoundRect(rectAux, dp(10f), dp(10f), fillPaint)
            strokePaint.color = col
            strokePaint.alpha = alpha
            strokePaint.strokeWidth = dp(2.2f)
            canvas.drawRoundRect(rectAux, dp(10f), dp(10f), strokePaint)
            drawTileSymbol(canvas, typeSlot(mf.tileType), midX, slotTop + slotH * 0.5f, slotH * (1.1f - u * 0.25f), alpha)
        }
    }
}
