package com.alpaca.bot

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.LinearInterpolator
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sin

enum class BoardViewMode {
    GAME_1TO1,   // Exact Crazy Alpaca c_2.txt positioning (ZERO smearing, huge crystal-clear tiles!)
    DEPTH_3D,    // Clamped subtle 3D stack perspective (never smears 20-layer towers!)
    LAYER_PEEL   // Interactive Layer Scrubber Bar — slide to peel away top layers & inspect hidden floors!
}

class LiveBoard3DView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val dm = resources.displayMetrics
    private fun dp(v: Float): Float = v * dm.density
    private fun sp(v: Float): Float = v * dm.scaledDensity

    private val renderer = BoardTileRenderer(dm.density, dm.scaledDensity)
    private val motion = BoardMotionEngine(dm.density)

    private var snap: LiveBoardSnapshot = LiveBoardSnapshot()
    private var sortedOrder: IntArray = IntArray(0)
    private var stackCountByIdx: IntArray = IntArray(360) { 1 }
    private var exactOccludedByIdx: BooleanArray = BooleanArray(360)
    private var prevUncovered: BooleanArray = BooleanArray(360)
    private var lastProcessedFxSeq: Long = 0L
    private var lastLoadedVersion: Long = -1L
    private var lastShowWarehouseRow: Boolean = false
    private var lastShowPeelBar: Boolean = false

    var isCompactStageMode: Boolean = false
        set(value) {
            field = value
            computeTransform()
            if (isShown && isWindowVis) invalidate()
        }

    var viewMode: BoardViewMode = BoardViewMode.GAME_1TO1
        set(value) {
            field = value
            if (value == BoardViewMode.LAYER_PEEL) {
                peelMaxLayer = snap.maxLayer.coerceAtLeast(0)
            }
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

    // Default OFF in 1:1 Crystal view for zero visual clutter (toggleable anytime via IDs button!)
    var showTypeIds: Boolean = false
        set(value) {
            field = value
            if (isShown && isWindowVis) invalidate()
        }

    var onTileInspected: ((String) -> Unit)? = null
    var onInsightUpdated: ((BoardLiveInsight) -> Unit)? = null
    var onTileStoryChanged: ((TileStoryReport?) -> Unit)? = null

    private var peelMaxLayer: Int = 0
    private var isDraggingPeelBar: Boolean = false
    private val rectPeelBar = RectF()
    private val rectPeelTrack = RectF()

    // Pinch-to-Zoom & Smooth Drag Pan State
    private var zoomScale: Float = 1.0f
    private var panX: Float = 0f
    private var panY: Float = 0f
    private var downX: Float = 0f
    private var downY: Float = 0f
    private var lastPanX: Float = 0f
    private var lastPanY: Float = 0f
    private var isPanning: Boolean = false
    private var didMultiTouch: Boolean = false
    private var lastTapMs: Long = 0L
    private val touchSlop: Float = ViewConfiguration.get(context).scaledTouchSlop.toFloat()

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            if (isCompactStageMode) return false
            val next = (zoomScale * detector.scaleFactor).coerceIn(1.0f, 2.6f)
            zoomScale = next
            if (zoomScale <= 1.02f) {
                zoomScale = 1.0f
                panX = 0f
                panY = 0f
            } else {
                clampPan()
            }
            invalidate()
            return true
        }
    })

    private var highlightType: Int = 0
    private val typeChipRects = Array(17) { RectF() }
    private val typeChipActive = BooleanArray(17)
    private val prevRemByType = IntArray(17)

    // Visual Spotlight Graph for Tapped Tile (Dim-the-Rest + Connector Lines!)
    private var inspectedIdx: Int = -1
    private var inspectPulseStartMs: Long = 0L
    private val depthTagByIdx = IntArray(360)   // -1=Blocking on top, 1=1st under, 2=2nd under, 3=3rd under
    private val connectedIndices = IntArray(32)
    private var connectedCount = 0

    private var isWindowVis: Boolean = true
    private var frameAnim: ValueAnimator? = null

    private var normMinX = 0f
    private var normMinY = 0f
    private var scaleK = 1f
    private var boardOriginX = 0f
    private var boardOriginY = 0f
    private var tileDrawW = 28f
    private var tileDrawH = 31.5f
    private var effLiftNormX = 0f
    private var effLiftNormY = 0f
    private var depthWallPx = 3f
    private var typeBarTopY = 0f
    private var typeBarBottomY = 0f
    private var peelBarTopY = 0f
    private var peelBarH = 0f
    private var whShelfTopY = 0f
    private var whShelfH = 0f
    private var whSlotW = 30f
    private var whStartX = 0f
    private var trayTopY = 0f
    private var traySlotW = 32f
    private var trayStartX = 0f

    private var cachedMatW = 0f
    private var cachedMatH = 0f
    private val matPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    private val rectRim = RectF()
    private val rectTray = RectF()
    private val rectWhShelf = RectF()
    private val rectHtBar = RectF()
    private val rectMiniPill = RectF()
    private val rectBoardClip = RectF()

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val linkLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        pathEffect = DashPathEffect(floatArrayOf(dp(5f), dp(3.5f)), 0f)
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

    private fun shouldShowWarehouseRow(): Boolean = !isCompactStageMode && (snap.isTrioBoard || snap.warehouseTiles.isNotEmpty())
    private fun shouldShowPeelBar(): Boolean = !isCompactStageMode && viewMode == BoardViewMode.LAYER_PEEL && snap.blocks.isNotEmpty() && snap.maxLayer > 0

    fun resetZoom() {
        zoomScale = 1.0f
        panX = 0f
        panY = 0f
        invalidate()
    }

    /** Programmatically jump the spotlight + 2-sentence Layman Story to ANY hidden/blocking tile! */
    fun inspectBlockByIndex(blockIdx: Int, autoPeelIfHidden: Boolean = false) {
        val n = snap.blocks.size
        if (blockIdx !in 0 until n) return
        if (blockIdx in snap.removed.indices && snap.removed[blockIdx]) return
        highlightType = 0
        if (autoPeelIfHidden && !isCompactStageMode) {
            val bLayer = snap.blocks[blockIdx].layer
            if (viewMode == BoardViewMode.LAYER_PEEL && bLayer > peelMaxLayer) {
                peelMaxLayer = bLayer
            }
        }
        applyInspection(blockIdx)
        val b = snap.blocks[blockIdx]
        motion.spawnShockwave(screenX(blockCenterX(b)), screenY(blockCenterY(b)), Color.parseColor("#00F5A0"), maxR = tileDrawH * zoomScale * 1.15f)
        syncAnimLoop()
        invalidate()
    }

    /** Programmatically spotlight all copies of a given tile type across the board. */
    fun spotlightType(tileType: Int) {
        clearInspection(notify = true)
        highlightType = if (highlightType == tileType) 0 else BoardTileRenderer.typeSlot(tileType)
        if (highlightType in 1..16) {
            val left = snap.remByType[highlightType]
            val open = snap.openByType[highlightType]
            onTileInspected?.invoke("Highlighting all ${BoardTileRenderer.typeName(highlightType)}: $left left ($open ready ✓, ${left - open} hidden 🔒)")
        } else {
            onTileInspected?.invoke("Tap any tile for a plain-English explanation • Pinch to zoom")
        }
        syncAnimLoop()
        invalidate()
    }

    /** Switches straight into Layer Peel mode sliced right at `targetLayer` so buried tiles are visible! */
    fun peelToLayer(targetLayer: Int) {
        if (isCompactStageMode || snap.blocks.isEmpty()) return
        val clamped = targetLayer.coerceIn(0, snap.maxLayer.coerceAtLeast(0))
        viewMode = BoardViewMode.LAYER_PEEL
        peelMaxLayer = clamped
        computeTransform()
        onTileInspected?.invoke("Peeled to Floor $clamped/${snap.maxLayer} — drag the green slider to explore other floors")
        invalidate()
    }

    private fun clampPan() {
        val maxPx = rectBoardClip.width() * 0.45f * (zoomScale - 1f)
        val maxPy = rectBoardClip.height() * 0.45f * (zoomScale - 1f)
        panX = panX.coerceIn(-maxPx, maxPx)
        panY = panY.coerceIn(-maxPy, maxPy)
    }

    fun renderSnapshot(newSnap: LiveBoardSnapshot) {
        val boardChanged = (newSnap.blocks !== snap.blocks) || (newSnap.totalCount != snap.totalCount)
        val now = System.currentTimeMillis()
        snap = newSnap
        val showWh = shouldShowWarehouseRow()
        val showPeel = shouldShowPeelBar()

        if (boardChanged || showWh != lastShowWarehouseRow || showPeel != lastShowPeelBar) {
            lastShowWarehouseRow = showWh
            lastShowPeelBar = showPeel
            if (boardChanged) {
                clearInspection(notify = true)
                highlightType = 0
                zoomScale = 1.0f
                panX = 0f
                panY = 0f
                peelMaxLayer = newSnap.maxLayer.coerceAtLeast(0)
                lastProcessedFxSeq = 0L
                motion.resetForNewBoard(triggerDealCascade = (isShown && isWindowVis && newSnap.blocks.isNotEmpty()))
                for (t in 1..16) prevRemByType[t] = if (t < newSnap.remByType.size) newSnap.remByType[t] else 0
                val n = newSnap.blocks.size
                sortedOrder = IntArray(n) { it }
                val sorted = sortedOrder.sortedWith(
                    compareBy<Int>({ newSnap.blocks[it].layer }, { newSnap.blocks[it].col }, { newSnap.blocks[it].row })
                )
                for (i in sorted.indices) sortedOrder[i] = sorted[i]
                for (i in 0 until minOf(n, prevUncovered.size)) {
                    prevUncovered[i] = isUncoveredRaw(i)
                }
            }
            computeTransform()
        } else {
            val n = minOf(newSnap.blocks.size, prevUncovered.size)
            var unlockedNow = 0
            for (i in 0 until n) {
                val live = !(i in newSnap.removed.indices && newSnap.removed[i])
                val unc = live && isUncoveredRaw(i)
                if (unc && !prevUncovered[i] && isShown && isWindowVis && unlockedNow < 4) {
                    val b = newSnap.blocks[i]
                    motion.triggerUnlockPulse(i, blockCenterX(b), blockCenterY(b), tileDrawH)
                    unlockedNow++
                }
                prevUncovered[i] = unc
            }

            for (t in 1..16) {
                val curCnt = if (t < newSnap.remByType.size) newSnap.remByType[t] else 0
                if (curCnt < prevRemByType[t] && isShown && isWindowVis) {
                    motion.typeChipPulseMs[t] = now
                }
                prevRemByType[t] = curCnt
            }
            if (highlightType in 1..16 && snap.remByType[highlightType] <= 0) {
                highlightType = 0
            }
            if (inspectedIdx >= 0) {
                if (inspectedIdx in snap.removed.indices && snap.removed[inspectedIdx]) {
                    clearInspection(notify = true)
                } else {
                    applyInspection(inspectedIdx)
                }
            }
        }

        BoardInsightEngine.computeDirectStackInfo(newSnap, stackCountByIdx, exactOccludedByIdx)
        onInsightUpdated?.invoke(BoardInsightEngine.computeLiveInsight(newSnap))

        if (newSnap.version != lastLoadedVersion) {
            lastLoadedVersion = newSnap.version
            if (isShown && isWindowVis) {
                for (ev in newSnap.recentFx) {
                    if (ev.seq <= lastProcessedFxSeq) continue
                    lastProcessedFxSeq = ev.seq
                    when (ev.kind) {
                        1 -> {
                            if (ev.blockIdx in snap.blocks.indices && width > 0) {
                                val b = snap.blocks[ev.blockIdx]
                                motion.spawnTileFlight(
                                    startX = screenX(blockCenterX(b)),
                                    startY = screenY(blockCenterY(b)),
                                    endX = traySlotCenterX(ev.targetSlot),
                                    endY = traySlotCenterY(),
                                    tileType = ev.tileType,
                                    targetSlot = ev.targetSlot,
                                    isWarehouseArc = false,
                                    tileH = tileDrawH * zoomScale
                                )
                            }
                            if (ev.targetSlot in motion.traySlotBounceMs.indices) motion.traySlotBounceMs[ev.targetSlot] = now + 175L
                        }
                        2 -> {
                            if (width > 0) {
                                val midSlot = (ev.targetSlot + 1).coerceIn(0, 6)
                                motion.spawnTripletBurst(ev.targetSlot, traySlotCenterX(midSlot), traySlotCenterY(), ev.tileType)
                            }
                        }
                        3 -> {
                            if (width > 0) {
                                motion.spawnHotTimeSweep(width * 0.5f, (typeBarBottomY + trayTopY) * 0.48f, width * 0.48f)
                            }
                        }
                        4 -> {
                            if (width > 0 && shouldShowWarehouseRow()) {
                                val startX = if (ev.sourceSlot in 0..6) traySlotCenterX(ev.sourceSlot) else if (ev.ownerTag == "S1") dp(20f) else width - dp(20f)
                                val startY = if (ev.sourceSlot in 0..6) traySlotCenterY() else whShelfTopY - dp(24f)
                                motion.spawnTileFlight(
                                    startX = startX,
                                    startY = startY,
                                    endX = whSlotCenterX(ev.targetSlot),
                                    endY = whSlotCenterY(),
                                    tileType = ev.tileType,
                                    targetSlot = ev.targetSlot,
                                    isWarehouseArc = true,
                                    tileH = tileDrawH
                                )
                            }
                            if (ev.targetSlot in motion.whSlotBounceMs.indices) motion.whSlotBounceMs[ev.targetSlot] = now + 170L
                        }
                        5 -> {
                            if (width > 0 && shouldShowWarehouseRow()) {
                                motion.spawnTileFlight(
                                    startX = whSlotCenterX(ev.sourceSlot),
                                    startY = whSlotCenterY(),
                                    endX = traySlotCenterX(ev.targetSlot),
                                    endY = traySlotCenterY(),
                                    tileType = ev.tileType,
                                    targetSlot = ev.targetSlot,
                                    isWarehouseArc = true,
                                    tileH = tileDrawH
                                )
                            }
                            if (ev.targetSlot in motion.traySlotBounceMs.indices) motion.traySlotBounceMs[ev.targetSlot] = now + 175L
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

    fun clearInspection(notify: Boolean = false) {
        val had = (inspectedIdx >= 0)
        inspectedIdx = -1
        connectedCount = 0
        depthTagByIdx.fill(0)
        if (notify && had) {
            onTileStoryChanged?.invoke(null)
        }
    }

    private fun applyInspection(rootIdx: Int) {
        val report = BoardInsightEngine.buildTileStory(snap, rootIdx)
        if (report == null) {
            clearInspection(notify = true)
            return
        }
        inspectedIdx = rootIdx
        inspectPulseStartMs = System.currentTimeMillis()
        depthTagByIdx.fill(0)
        connectedCount = 0

        for (r in report.blockingTiles) {
            if (r.blockIdx < depthTagByIdx.size) depthTagByIdx[r.blockIdx] = -1
            if (connectedCount < connectedIndices.size) connectedIndices[connectedCount++] = r.blockIdx
        }
        for (r in report.layer1Tiles) {
            if (r.blockIdx < depthTagByIdx.size) depthTagByIdx[r.blockIdx] = 1
            if (connectedCount < connectedIndices.size) connectedIndices[connectedCount++] = r.blockIdx
        }
        for (r in report.layer2Tiles) {
            if (r.blockIdx < depthTagByIdx.size) depthTagByIdx[r.blockIdx] = 2
            if (connectedCount < connectedIndices.size) connectedIndices[connectedCount++] = r.blockIdx
        }
        for (r in report.layer3Tiles) {
            if (r.blockIdx < depthTagByIdx.size) depthTagByIdx[r.blockIdx] = 3
        }

        onTileStoryChanged?.invoke(report)
    }

    private fun isUncoveredRaw(idx: Int): Boolean {
        if (idx !in snap.covers.indices) return true
        val cov = snap.covers[idx]
        for (c in cov) {
            if (c in snap.removed.indices && !snap.removed[c]) return false
        }
        return true
    }

    private fun isUncoveredInView(idx: Int): Boolean {
        if (viewMode != BoardViewMode.LAYER_PEEL) return isUncoveredRaw(idx)
        if (idx !in snap.covers.indices) return true
        for (c in snap.covers[idx]) {
            if (c in snap.removed.indices && !snap.removed[c] && snap.blocks[c].layer <= peelMaxLayer) {
                return false
            }
        }
        return true
    }

    private fun computeTransform() {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        typeBarTopY = dp(6f)
        typeBarBottomY = if (!isCompactStageMode && snap.blocks.isNotEmpty()) dp(36f) else dp(4f)

        val trayAreaH = if (isCompactStageMode) dp(50f) else dp(78f)
        trayTopY = (h - trayAreaH).coerceAtLeast(typeBarBottomY + dp(68f))

        val showWh = shouldShowWarehouseRow()
        whShelfH = if (showWh) dp(45f) else 0f
        whShelfTopY = (trayTopY - whShelfH - if (showWh) dp(3f) else 0f).coerceAtLeast(typeBarBottomY + dp(56f))

        val showPeel = shouldShowPeelBar()
        peelBarH = if (showPeel) dp(36f) else 0f
        val peelAnchorBot = if (showWh) whShelfTopY - dp(3f) else trayTopY - dp(3f)
        peelBarTopY = (peelAnchorBot - peelBarH).coerceAtLeast(typeBarBottomY + dp(46f))

        val boardBottomLimit = when {
            showPeel -> peelBarTopY - dp(2f)
            showWh -> whShelfTopY - dp(2f)
            else -> trayTopY - dp(2f)
        }

        val slotGap = if (isCompactStageMode) dp(3.0f) else dp(4.0f)
        val dockInnerPad = dp(14f)
        traySlotW = ((w - dockInnerPad * 2f - slotGap * 6f) / 7f).coerceIn(dp(22f), dp(46f))
        val totalTrayW = traySlotW * 7f + slotGap * 6f
        trayStartX = (w - totalTrayW) * 0.5f

        whSlotW = (traySlotW * 0.90f).coerceIn(dp(28f), dp(40f))
        whStartX = w - dp(16f) - (whSlotW * 3f + dp(6f) * 2f)

        rectBoardClip.set(dp(5f), typeBarBottomY, w - dp(5f), boardBottomLimit)

        val blocks = snap.blocks
        if (blocks.isEmpty()) return

        val maxL = snap.maxLayer.coerceAtLeast(1).toFloat()
        if (viewMode == BoardViewMode.DEPTH_3D) {
            effLiftNormX = (9f / maxL).coerceIn(0.55f, 1.8f)
            effLiftNormY = (24f / maxL).coerceIn(1.3f, 4.0f)
        } else {
            effLiftNormX = 0f
            effLiftNormY = 0f
        }

        var minX = Float.MAX_VALUE
        var maxX = -Float.MAX_VALUE
        var minY = Float.MAX_VALUE
        var maxY = -Float.MAX_VALUE

        for (b in blocks) {
            val lx = b.row * 5.0f - b.layer * effLiftNormX
            val ty = b.col * 4.5f - b.layer * effLiftNormY
            val rx = lx + 80f + 2f
            val by = ty + 90f + 2f
            if (lx < minX) minX = lx
            if (rx > maxX) maxX = rx
            if (ty < minY) minY = ty
            if (by > maxY) maxY = by
        }

        val spanW = (maxX - minX).coerceAtLeast(80f)
        val spanH = (maxY - minY).coerceAtLeast(90f)

        val padX = if (isCompactStageMode) dp(7f) else dp(9f)
        val padTop = dp(6f)
        val padBot = dp(6f)
        val availW = (w - padX * 2f).coerceAtLeast(dp(40f))
        val availH = ((boardBottomLimit - typeBarBottomY) - padTop - padBot).coerceAtLeast(dp(40f))

        val maxScale = dp(58f) / 80f
        val k = min(min(availW / spanW, availH / spanH), maxScale).coerceAtLeast(0.08f)

        normMinX = minX
        normMinY = minY
        scaleK = k
        // EXACT ZERO-OVERLAP 77.5 x 87.5 inside 80 x 90 cell -> crisp 2.5u gap between every adjacent tile!
        tileDrawW = 77.5f * k
        tileDrawH = 87.5f * k
        depthWallPx = (10.0f * k).coerceIn(dp(1.8f), dp(5.0f))

        val drawnW = spanW * k
        val drawnH = spanH * k
        boardOriginX = (w - drawnW) * 0.5f
        boardOriginY = typeBarBottomY + padTop + (availH - drawnH) * 0.5f
    }

    private fun blockCenterX(b: BlockInfo): Float {
        val lx = b.row * 5.0f - b.layer * effLiftNormX
        return boardOriginX + (lx - normMinX) * scaleK + 40f * scaleK
    }

    private fun blockCenterY(b: BlockInfo): Float {
        val ty = b.col * 4.5f - b.layer * effLiftNormY
        return boardOriginY + (ty - normMinY) * scaleK + 45f * scaleK
    }

    private fun screenX(bx: Float): Float {
        val cx = rectBoardClip.centerX()
        return cx + (bx - cx) * zoomScale + panX
    }

    private fun screenY(by: Float): Float {
        val cy = rectBoardClip.centerY()
        return cy + (by - cy) * zoomScale + panY
    }

    private fun traySlotCenterX(slot: Int): Float {
        val gap = if (isCompactStageMode) dp(3.0f) else dp(4.0f)
        return trayStartX + slot.coerceIn(0, 6) * (traySlotW + gap) + traySlotW * 0.5f
    }

    private fun traySlotCenterY(): Float = if (isCompactStageMode) trayTopY + dp(25f) else trayTopY + dp(50f)
    private fun whSlotCenterX(slot: Int): Float = whStartX + slot.coerceIn(0, 2) * (whSlotW + dp(6f)) + whSlotW * 0.5f
    private fun whSlotCenterY(): Float = whShelfTopY + whShelfH * 0.5f

    private fun syncAnimLoop() {
        val now = System.currentTimeMillis()
        val shouldRun = isShown && isWindowVis && visibility == VISIBLE &&
            (motion.hasActiveMotion(now) || (inspectedIdx >= 0 && !isCompactStageMode))
        if (shouldRun) {
            if (frameAnim?.isRunning == true) return
            frameAnim = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 1000L
                repeatCount = ValueAnimator.INFINITE
                interpolator = LinearInterpolator()
                addUpdateListener {
                    if (!isShown || !isWindowVis) {
                        stopAnimLoop()
                        return@addUpdateListener
                    }
                    val tNow = System.currentTimeMillis()
                    motion.step(tNow)
                    invalidate()
                    if (!motion.hasActiveMotion(tNow) && (inspectedIdx < 0 || isCompactStageMode)) {
                        stopAnimLoop()
                    }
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

    private fun updatePeelFromTouchX(tx: Float) {
        if (rectPeelTrack.width() <= 1f || snap.maxLayer <= 0) return
        val frac = ((tx - rectPeelTrack.left) / rectPeelTrack.width()).coerceIn(0f, 1f)
        val nextL = (frac * snap.maxLayer + 0.5f).toInt().coerceIn(0, snap.maxLayer)
        if (nextL != peelMaxLayer) {
            peelMaxLayer = nextL
            val hiddenAbove = snap.maxLayer - peelMaxLayer
            val msg = if (hiddenAbove == 0) {
                "Peel View: Showing ALL floors (0 to ${snap.maxLayer})"
            } else {
                "Peel View: Peeled $hiddenAbove top floor${if (hiddenAbove == 1) "" else "s"} — Viewing Floors 0..$peelMaxLayer"
            }
            onTileInspected?.invoke(msg)
            invalidate()
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (snap.blocks.isEmpty()) return true
        if (!isCompactStageMode) {
            scaleDetector.onTouchEvent(event)
            if (event.pointerCount > 1) didMultiTouch = true
        }

        val tx = event.x
        val ty = event.y

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = tx
                downY = ty
                lastPanX = tx
                lastPanY = ty
                isPanning = false
                didMultiTouch = false
                if (shouldShowPeelBar() && rectPeelBar.contains(tx, ty)) {
                    isDraggingPeelBar = true
                    parent?.requestDisallowInterceptTouchEvent(true)
                    updatePeelFromTouchX(tx)
                    return true
                }
                if (zoomScale > 1.02f) {
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (isDraggingPeelBar) {
                    updatePeelFromTouchX(tx)
                    return true
                }
                if (!scaleDetector.isInProgress && zoomScale > 1.02f && !didMultiTouch) {
                    val dx = tx - lastPanX
                    val dy = ty - lastPanY
                    if (!isPanning && (abs(tx - downX) > touchSlop || abs(ty - downY) > touchSlop)) {
                        isPanning = true
                    }
                    if (isPanning) {
                        panX += dx
                        panY += dy
                        clampPan()
                        invalidate()
                    }
                    lastPanX = tx
                    lastPanY = ty
                    return true
                }
            }
            MotionEvent.ACTION_UP -> {
                if (isDraggingPeelBar) {
                    isDraggingPeelBar = false
                    parent?.requestDisallowInterceptTouchEvent(false)
                    return true
                }
                parent?.requestDisallowInterceptTouchEvent(false)
                if (didMultiTouch || isPanning || scaleDetector.isInProgress) {
                    isPanning = false
                    return true
                }
                val now = System.currentTimeMillis()
                if (zoomScale > 1.02f && (now - lastTapMs) < 280L) {
                    resetZoom()
                    onTileInspected?.invoke("Zoom reset to 1.0x • Tap any tile to inspect")
                    lastTapMs = 0L
                    return true
                }
                lastTapMs = now
                handleSingleTap(tx, ty)
            }
            MotionEvent.ACTION_CANCEL -> {
                isDraggingPeelBar = false
                isPanning = false
                parent?.requestDisallowInterceptTouchEvent(false)
            }
        }
        return true
    }

    private fun handleSingleTap(tx: Float, ty: Float) {
        // 1. Tap on top Live Remaining Type Hint Strip
        if (!isCompactStageMode && ty <= typeBarBottomY + dp(4f)) {
            for (t in 1..16) {
                if (typeChipActive[t] && typeChipRects[t].contains(tx, ty)) {
                    spotlightType(t)
                    return
                }
            }
        }

        // 2. Hit-test topmost visible tile under finger
        val halfW = tileDrawW * 0.5f * zoomScale
        val halfH = tileDrawH * 0.5f * zoomScale
        for (k in sortedOrder.lastIndex downTo 0) {
            val idx = sortedOrder[k]
            if (idx in snap.removed.indices && snap.removed[idx]) continue
            val b = snap.blocks[idx]
            if (viewMode == BoardViewMode.LAYER_PEEL && b.layer > peelMaxLayer) continue
            val sx = screenX(blockCenterX(b))
            val sy = screenY(blockCenterY(b))
            if (tx >= sx - halfW && tx <= sx + halfW && ty >= sy - halfH && ty <= sy + halfH) {
                highlightType = 0
                if (idx == inspectedIdx) {
                    clearInspection(notify = true)
                    onTileInspected?.invoke("Tap any tile for a plain-English explanation • Pinch to zoom")
                } else {
                    applyInspection(idx)
                    motion.spawnShockwave(sx, sy, Color.parseColor("#00F5A0"), maxR = tileDrawH * zoomScale * 1.15f)
                }
                syncAnimLoop()
                invalidate()
                return
            }
        }

        // 3. Tap empty area clears inspector / spotlight
        if (inspectedIdx >= 0 || highlightType != 0) {
            clearInspection(notify = true)
            highlightType = 0
            onTileInspected?.invoke("Tap any tile for a plain-English explanation • Pinch to zoom")
            syncAnimLoop()
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        // Subtle high-contrast emerald-slate table mat so ivory porcelain tiles pop crystal clear!
        if (rectBoardClip.width() > 0f && rectBoardClip.height() > 0f) {
            if (rectBoardClip.width() != cachedMatW || rectBoardClip.height() != cachedMatH) {
                cachedMatW = rectBoardClip.width()
                cachedMatH = rectBoardClip.height()
                matPaint.shader = RadialGradient(
                    rectBoardClip.centerX(),
                    rectBoardClip.centerY(),
                    maxOf(cachedMatW, cachedMatH) * 0.72f,
                    intArrayOf(Color.parseColor("#24153B34"), Color.parseColor("#180A1724"), Color.parseColor("#0C060B12")),
                    floatArrayOf(0f, 0.58f, 1f),
                    Shader.TileMode.CLAMP
                )
            }
            canvas.drawRoundRect(rectBoardClip, dp(16f), dp(16f), matPaint)
        }

        val blocks = snap.blocks
        if (blocks.isEmpty()) {
            val cy = trayTopY * 0.46f
            strokePaint.color = Color.parseColor("#243347")
            strokePaint.strokeWidth = dp(1.5f)
            canvas.drawCircle(w * 0.5f, cy, dp(38f), strokePaint)
            strokePaint.color = Color.parseColor("#4400D4FF")
            canvas.drawCircle(w * 0.5f, cy, dp(24f), strokePaint)
            emptyTitlePaint.textSize = if (isCompactStageMode) sp(12.5f) else sp(14.5f)
            canvas.drawText("1:1 CRAZY ALPACA ARENA", w * 0.5f, cy + dp(56f), emptyTitlePaint)
            emptySubPaint.textSize = sp(11f)
            val subHint = if (snap.hasRecordedMatch) "Tap '▶ Replay' to watch your last match cleanly" else "Start a match or tap '▶ Demo' to explore crystal 1:1 tiles"
            canvas.drawText(subHint, w * 0.5f, cy + dp(73f), emptySubPaint)
            drawTrayDock(canvas)
            return
        }

        val now = System.currentTimeMillis()
        val pulseFrac = if (inspectedIdx >= 0) {
            (0.5f + 0.5f * sin(((now - inspectPulseStartMs) % 1400L) * (Math.PI * 2.0 / 1400.0)).toFloat())
        } else 0f

        drawLiveTypeHintBar(canvas, now)

        val corner = (tileDrawW * 0.17f).coerceIn(dp(3.5f), dp(7.8f))
        val hasSpot = (highlightType in 1..16)
        val hasInspect = (inspectedIdx >= 0 && !isCompactStageMode)
        val showStackPips = (viewMode == BoardViewMode.GAME_1TO1 && !isCompactStageMode && !hasInspect)
        val cullExactUnder = (viewMode == BoardViewMode.GAME_1TO1 && !isXRayEnabled && !hasInspect && !hasSpot)

        // 1. Clipped Board Viewport (Zero-Overlap Tiles + Dim-the-Rest Spotlight + Connector Lines!)
        canvas.save()
        canvas.clipRect(rectBoardClip)
        if (zoomScale > 1.001f || panX != 0f || panY != 0f) {
            canvas.translate(panX, panY)
            canvas.scale(zoomScale, zoomScale, rectBoardClip.centerX(), rectBoardClip.centerY())
        }

        for (k in sortedOrder.indices) {
            val idx = sortedOrder[k]
            if (idx in snap.removed.indices && snap.removed[idx]) continue
            val b = blocks[idx]
            if (viewMode == BoardViewMode.LAYER_PEEL && b.layer > peelMaxLayer) continue
            if (cullExactUnder && idx < exactOccludedByIdx.size && exactOccludedByIdx[idx]) continue

            val ts = BoardTileRenderer.typeSlot(b.type)
            val uncovered = isUncoveredInView(idx)
            val sDepth = if (idx < depthTagByIdx.size) depthTagByIdx[idx] else 0
            val isSel = (idx == inspectedIdx)
            val spotMatch = hasSpot && (ts == highlightType)
            val dimThis = (hasSpot && !spotMatch) || (hasInspect && !isSel && sDepth == 0)
            val dealP = motion.dealProgressForLayer(b.layer, snap.maxLayer, now)
            val unlockGlow = motion.unlockGlowFraction(idx, now)
            val popScale = if (unlockGlow > 0.05f) 1.0f + sin(unlockGlow * Math.PI).toFloat() * 0.11f else 1.0f
            val dealLiftY = (1f - dealP) * dp(24f)
            val dealScale = 0.88f + 0.12f * dealP
            val pipCnt = if (showStackPips && uncovered && idx < stackCountByIdx.size) stackCountByIdx[idx] else 1

            renderer.drawTileCard(
                canvas = canvas,
                cx = blockCenterX(b),
                cy = blockCenterY(b) - dealLiftY,
                halfW = tileDrawW * 0.5f * dealScale * popScale,
                halfH = tileDrawH * 0.5f * dealScale * popScale,
                tSlot = ts,
                uncovered = uncovered,
                classicIvory = isClassicIvoryStyle,
                xRayOn = isXRayEnabled,
                drawShadow = (uncovered || viewMode == BoardViewMode.DEPTH_3D),
                isInspected = isSel,
                stackDepth = sDepth,
                isTypeSpotlight = spotMatch,
                dimBySpotlight = dimThis,
                depthWall = depthWallPx,
                corner = corner,
                showIdBadge = (showTypeIds && !isCompactStageMode),
                pulseFrac = pulseFrac,
                unlockGlowFrac = unlockGlow,
                stackCountPip = pipCnt
            )
        }

        // Draw crisp glowing connector lines between the selected tile and its direct blockers / hidden tiles!
        if (hasInspect && inspectedIdx in blocks.indices) {
            val root = blocks[inspectedIdx]
            val rx = blockCenterX(root)
            val ry = blockCenterY(root)
            linkLinePaint.strokeWidth = dp(1.8f) / zoomScale
            for (ci in 0 until connectedCount) {
                val tid = connectedIndices[ci]
                if (tid !in blocks.indices || tid == inspectedIdx) continue
                val tb = blocks[tid]
                val dep = if (tid < depthTagByIdx.size) depthTagByIdx[tid] else 0
                if (dep != -1 && dep != 1) continue
                val tx = blockCenterX(tb)
                val ty = blockCenterY(tb)
                if (abs(tx - rx) < dp(2f) && abs(ty - ry) < dp(2f)) continue
                linkLinePaint.color = if (dep == -1) Color.parseColor("#DDFF3366") else Color.parseColor("#DD00D4FF")
                canvas.drawLine(rx, ry, tx, ty, linkLinePaint)
            }
        }
        canvas.restore()

        if (zoomScale > 1.05f && !isCompactStageMode) {
            val zTxt = String.format("%.1fx • 2×Tap Reset", zoomScale)
            rectMiniPill.set(rectBoardClip.right - dp(96f), rectBoardClip.top + dp(5f), rectBoardClip.right - dp(6f), rectBoardClip.top + dp(23f))
            fillPaint.color = Color.parseColor("#DD071422")
            canvas.drawRoundRect(rectMiniPill, dp(9f), dp(9f), fillPaint)
            strokePaint.color = Color.parseColor("#AA00D4FF")
            strokePaint.strokeWidth = dp(1f)
            canvas.drawRoundRect(rectMiniPill, dp(9f), dp(9f), strokePaint)
            badgePaint.textSize = sp(8.2f)
            badgePaint.color = Color.parseColor("#00D4FF")
            canvas.drawText(zTxt, rectMiniPill.centerX(), rectMiniPill.bottom - dp(5f), badgePaint)
        }

        drawPeelScrubberBar(canvas)
        drawWarehouseShelf(canvas, now)
        drawTrayDock(canvas, now)
        motion.drawFlyersAndParticles(canvas, renderer, tileDrawW, tileDrawH, depthWallPx, corner, isClassicIvoryStyle, now)
    }

    private fun drawPeelScrubberBar(canvas: Canvas) {
        if (!shouldShowPeelBar()) return
        val w = width.toFloat()
        val pad = dp(6f)
        rectPeelBar.set(pad, peelBarTopY, w - pad, peelBarTopY + peelBarH)

        fillPaint.color = Color.parseColor("#E60A1624")
        fillPaint.alpha = 255
        canvas.drawRoundRect(rectPeelBar, dp(11f), dp(11f), fillPaint)
        strokePaint.color = Color.parseColor("#AA00F5A0")
        strokePaint.strokeWidth = dp(1.05f)
        canvas.drawRoundRect(rectPeelBar, dp(11f), dp(11f), strokePaint)

        calloutTitlePaint.textSize = sp(9.0f)
        calloutTitlePaint.color = Color.parseColor("#00F5A0")
        val lbl = "FLOOR PEEL 0..$peelMaxLayer/${snap.maxLayer}"
        canvas.drawText(lbl, rectPeelBar.left + dp(11f), rectPeelBar.centerY() + dp(3.2f), calloutTitlePaint)

        val trackLeft = rectPeelBar.left + dp(118f)
        val trackRight = rectPeelBar.right - dp(14f)
        val trackCy = rectPeelBar.centerY()
        rectPeelTrack.set(trackLeft, trackCy - dp(3.5f), trackRight, trackCy + dp(3.5f))

        fillPaint.color = Color.parseColor("#1D2E42")
        canvas.drawRoundRect(rectPeelTrack, dp(3.5f), dp(3.5f), fillPaint)

        val frac = if (snap.maxLayer > 0) (peelMaxLayer.toFloat() / snap.maxLayer.toFloat()).coerceIn(0f, 1f) else 1f
        val knobX = trackLeft + rectPeelTrack.width() * frac
        rectMiniPill.set(trackLeft, trackCy - dp(3.5f), knobX, trackCy + dp(3.5f))
        fillPaint.color = Color.parseColor("#00F5A0")
        canvas.drawRoundRect(rectMiniPill, dp(3.5f), dp(3.5f), fillPaint)

        fillPaint.color = Color.parseColor("#5500F5A0")
        canvas.drawCircle(knobX, trackCy, dp(10.5f), fillPaint)
        fillPaint.color = Color.WHITE
        canvas.drawCircle(knobX, trackCy, dp(6.0f), fillPaint)
    }

    private fun drawLiveTypeHintBar(canvas: Canvas, now: Long) {
        for (i in 1..16) typeChipActive[i] = false
        if (isCompactStageMode || snap.blocks.isEmpty()) return

        val w = width.toFloat()
        val barL = dp(6f)
        val barR = w - dp(6f)
        val barH = dp(24f)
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
            val pulseAge = now - motion.typeChipPulseMs[t]
            val pulsing = motion.typeChipPulseMs[t] > 0L && pulseAge in 0L..250L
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

            renderer.drawSymbol(canvas, t, r.left + actualChipW * 0.34f, r.centerY(), dp(14.8f), 255)
            badgePaint.textSize = if (actualChipW < dp(32f)) sp(8.0f) else sp(9.2f)
            badgePaint.color = if (isSel || pulsing) Color.parseColor("#00F5A0") else Color.parseColor("#E6EEF8")
            canvas.drawText("$cnt", r.left + actualChipW * 0.75f, r.centerY() + dp(3.1f), badgePaint)

            xCur += actualChipW + gap
            drawn++
        }
    }

    private fun drawWarehouseShelf(canvas: Canvas, now: Long) {
        if (!shouldShowWarehouseRow()) return
        val w = width.toFloat()
        val pad = dp(6f)
        rectWhShelf.set(pad, whShelfTopY, w - pad, whShelfTopY + whShelfH)

        fillPaint.color = Color.parseColor("#E00A1624")
        fillPaint.alpha = 255
        canvas.drawRoundRect(rectWhShelf, dp(12f), dp(12f), fillPaint)
        strokePaint.color = if (snap.warehouseTiles.isNotEmpty()) Color.parseColor("#AA00F5A0") else Color.parseColor("#4400D4FF")
        strokePaint.strokeWidth = dp(1.05f)
        canvas.drawRoundRect(rectWhShelf, dp(12f), dp(12f), strokePaint)

        calloutTitlePaint.textSize = sp(9.4f)
        calloutTitlePaint.color = Color.parseColor("#00D4FF")
        canvas.drawText("📦 TRIO WAREHOUSE", rectWhShelf.left + dp(12f), whShelfTopY + dp(19f), calloutTitlePaint)

        calloutSubPaint.textSize = sp(8.2f)
        calloutSubPaint.color = if (snap.warehouseTiles.isNotEmpty()) Color.parseColor("#00F5A0") else Color.parseColor("#7E93AC")
        val subStr = if (snap.warehouseTiles.isNotEmpty()) {
            "${snap.warehouseTiles.size}/3 Shared • Live Sync"
        } else {
            "0/3 Empty • YOU / S1 / S2"
        }
        canvas.drawText(subStr, rectWhShelf.left + dp(12f), whShelfTopY + dp(33f), calloutSubPaint)

        val slotH = (whShelfH - dp(10f)).coerceIn(dp(29f), dp(36f))
        val slotTop = whShelfTopY + (whShelfH - slotH) * 0.5f - dp(1f)
        val gap = dp(6f)
        val corner = dp(6.5f)

        for (i in 0 until 3) {
            val sx = whStartX + i * (whSlotW + gap)
            rectRim.set(sx, slotTop, sx + whSlotW, slotTop + slotH)
            if (i < snap.warehouseTiles.size) {
                val wt = snap.warehouseTiles[i]
                val ts = BoardTileRenderer.typeSlot(wt.tileType)
                val bStart = motion.whSlotBounceMs[i]
                val bScale = if (bStart > 0L && now >= bStart && now - bStart < 200L) {
                    1.0f + sin(((now - bStart).toFloat() / 200f) * Math.PI).toFloat() * 0.16f
                } else 1.0f
                renderer.drawTileCard(
                    canvas = canvas,
                    cx = sx + whSlotW * 0.5f,
                    cy = slotTop + slotH * 0.5f,
                    halfW = whSlotW * 0.5f * bScale,
                    halfH = slotH * 0.5f * bScale,
                    tSlot = ts,
                    uncovered = true,
                    classicIvory = isClassicIvoryStyle,
                    xRayOn = false,
                    drawShadow = true,
                    isInspected = false,
                    stackDepth = 0,
                    isTypeSpotlight = (highlightType == ts),
                    dimBySpotlight = false,
                    depthWall = dp(2.0f),
                    corner = corner,
                    showIdBadge = false,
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

    private fun drawTrayDock(canvas: Canvas, now: Long = System.currentTimeMillis()) {
        val w = width.toFloat()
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
            val barY = trayTopY + dp(8f)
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
            slotTop = trayTopY + dp(25f)
            slotH = (height - dp(10f) - slotTop).coerceIn(dp(33f), dp(43f))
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
                val ts = BoardTileRenderer.typeSlot(snap.trayTypes[i])
                val bStart = motion.traySlotBounceMs[i]
                val bounceScale = if (bStart > 0L && now >= bStart && now - bStart < 200L) {
                    1.0f + sin(((now - bStart).toFloat() / 200f) * Math.PI).toFloat() * 0.14f
                } else 1.0f
                renderer.drawTileCard(
                    canvas = canvas,
                    cx = sx + traySlotW * 0.5f,
                    cy = slotTop + slotH * 0.5f,
                    halfW = traySlotW * 0.5f * bounceScale,
                    halfH = slotH * 0.5f * bounceScale,
                    tSlot = ts,
                    uncovered = true,
                    classicIvory = isClassicIvoryStyle,
                    xRayOn = false,
                    drawShadow = true,
                    isInspected = isSosSlot,
                    stackDepth = 0,
                    isTypeSpotlight = (highlightType == ts),
                    dimBySpotlight = false,
                    depthWall = dp(2.0f),
                    corner = corner,
                    showIdBadge = (showTypeIds && !isCompactStageMode),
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

        motion.drawTrayMatchFlashes(canvas, renderer, trayStartX, traySlotW, gap, slotTop, slotH, now)
    }
}
